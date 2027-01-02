package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** No loan may be live across a wait, also when the wait is behind a call into another file. */
final class CrossFileWaitingCallTest {
    private static final String WAIT = "{ val Channel<int> ch = Channel.new<int>(1); val n = readch ch; return; }";
    private static final String QUICK = "{ stdio.stdout.write(\"x\"); return; }";

    /** The handler holds its exchange while {@code call} runs. */
    private static String handler(String call) {
        return "pub fnc handle(mut HttpExchange exchange): void { " + call + " return; }\n";
    }

    private static void accepted(Map<String, String> sources) { new IncrementalCompiler().compile(sources); }

    private static void refused(Map<String, String> sources) {
        var failure = assertThrows(SourceUnitDiagnosticException.class, () -> new IncrementalCompiler().compile(sources));
        assertEquals("main.atto", failure.unitId());
        assertTrue(failure.getMessage().contains("Atto ownership error: E_LOAN_SUSPEND: cannot call")
                && failure.getMessage().endsWith("it reaches a wait in another file"), failure::getMessage);
    }

    /** Each has a function {@code label} in the other file, with the body {@code BODY}. */
    static Stream<Map<String, String>> waysIntoAnotherFile() {
        String module = "define pub module lab as\n pub fnc label(): void BODY\nend";
        String use = "import module lab from \"./label.atto\";\n";
        String function = "pub fnc label(): void BODY";
        String imported = "import fnc label from \"./label.atto\";\n";
        return Stream.of(
                Map.of("label.atto", module, "main.atto", use + handler("lab.label();")),
                Map.of("label.atto", module, "main.atto",
                        use + "fnc mid(): void { lab.label(); return; }\n" + handler("mid();")),
                Map.of("label.atto", function, "main.atto",
                        imported + "fnc mid(): void { label(); return; }\n" + handler("mid();")),
                Map.of("label.atto", function, "main.atto", imported + handler("outer();")
                        + "fnc outer(): void { mid(); return; }\nfnc mid(): void { label(); return; }\n"),
                Map.of("label.atto", "fnc slow(): void BODY\npub fnc label(): void { slow(); return; }", "main.atto",
                        imported + "fnc mid(): void { label(); return; }\n" + handler("mid();")),
                Map.of("label.atto", "pub define class Lab as\n pub static fnc label(): void BODY\nend", "main.atto",
                        "import class Lab from \"./label.atto\";\n" + handler("Lab.label();")),
                Map.of("deep.atto", function, "label.atto", "import fnc label from \"./deep.atto\";\n"
                                + "define pub module lab as\n pub fnc go(): void { label(); return; }\nend",
                        "main.atto", use + handler("lab.go();")));
    }

    private static Map<String, String> with(Map<String, String> sources, String body) {
        var out = new java.util.HashMap<String, String>();
        sources.forEach((file, text) -> out.put(file, text.replace("BODY", body)));
        return out;
    }

    @ParameterizedTest
    @MethodSource("waysIntoAnotherFile")
    void aWaitInAnotherFileIsRefusedUnderALoan(Map<String, String> sources) { refused(with(sources, WAIT)); }

    /** Writing to stdout is not proven to return at once, but it is no known wait either. */
    @ParameterizedTest
    @MethodSource("waysIntoAnotherFile")
    void aCallThatIsNotKnownToWaitStaysAccepted(Map<String, String> sources) { accepted(with(sources, QUICK)); }

    @ParameterizedTest
    @MethodSource("waysIntoAnotherFile")
    void theSameWaitIsAcceptedWithoutALoan(Map<String, String> sources) {
        var free = new java.util.HashMap<>(with(sources, WAIT));
        free.computeIfPresent("main.atto", (file, text) -> text.replace("mut HttpExchange exchange", ""));
        accepted(free);
    }

    /** {@code a} borrows {@code b} until its last use. */
    @Test
    void anArrowLoanFollowsTheSameRule() {
        String imports = "import fnc label from \"./label.atto\";\nfnc mid(): void { label(); return; }\n";
        String label = "pub fnc label(): void BODY";
        String main = imports + "define class Parcel as pub let int value = 42; end\n"
                + "pub fnc main(): int { let b = new Parcel(); let a <- b; mid(); return a.value; }";
        accepted(Map.of("label.atto", label.replace("BODY", QUICK), "main.atto", main));
        refused(Map.of("label.atto", label.replace("BODY", WAIT), "main.atto", main));
        accepted(Map.of("label.atto", label.replace("BODY", WAIT), "main.atto", main.replace("let a <- b;", "let a = 1;")
                .replace("a.value", "a")));
    }

    /** The signature stays the same, so the caller's file is not compiled again. Its loan must still be refused. */
    @ParameterizedTest
    @MethodSource("waysIntoAnotherFile")
    void anUnchangedCallerIsCheckedAgain(Map<String, String> sources) {
        var compiler = new IncrementalCompiler();
        compiler.compile(with(sources, QUICK));
        assertThrows(SourceUnitDiagnosticException.class, () -> compiler.compile(with(sources, WAIT)));
        assertTrue(compiler.compile(with(sources, QUICK.replace("x", "y"))).reused("main.atto"));
    }

    @Test
    void twoFilesCanCallEachOther() {
        String there = "import fnc back from \"./main.atto\";\npub fnc label(int n): void { if n == 0 then pause(); fi back(n); return; }\n"
                + "fnc pause(): void BODY";
        String main = "import fnc label from \"./label.atto\";\npub fnc back(int n): void { label(n); return; }\n"
                + handler("back(1);");
        accepted(Map.of("label.atto", there.replace("BODY", QUICK), "main.atto", main));
        refused(Map.of("label.atto", there.replace("BODY", WAIT), "main.atto", main));
    }
}
