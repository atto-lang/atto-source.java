package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A caller may keep a loan during a call into another file only if that function cannot wait. */
final class ImportedCallUnderLoanTest {
    private static final String CALLER = """
            import fnc label from "./label.atto";
            pub fnc handle(mut HttpExchange exchange): void { label(exchange); return; }
            """;

    private static IncrementalCompiler.BuildResult build(String label, String caller) {
        return new IncrementalCompiler().compile(Map.of("label.atto", label, "main.atto", caller));
    }

    private static void refused(String label, String caller) {
        var failure = assertThrows(SourceUnitDiagnosticException.class, () -> build(label, caller));
        assertEquals("main.atto", failure.unitId());
        assertTrue(failure.detail().contains("E_LOAN_SUSPEND")
                && failure.detail().contains("is not proven to return without waiting"), failure::detail);
    }

    @Test
    void aFunctionInAnotherFileCanBorrowTheExchange() {
        build("pub fnc label(mut HttpExchange exchange): void { exchange.set_header(\"X-A\", \"b\"); return; }", CALLER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if exchange.header(\"A\") == \"\" then exchange.set_header(\"X-A\", \"none\"); fi return;",
            "exchange.respond(200, \"text/plain\", \"ok\"); return;",
            "note(exchange); return;"})
    void otherBodiesThatCannotWaitAreAccepted(String body) {
        build("fnc note(mut HttpExchange exchange): void { exchange.set_header(\"X-N\", exchange.query(\"n\")); return; }\n"
                + "pub fnc label(mut HttpExchange exchange): void { " + body + " }", CALLER);
    }

    /** The caller holds its exchange, and the other function does not take it. */
    private static final String HOLDS = CALLER.replace("label(exchange)", "label()");

    @ParameterizedTest
    @ValueSource(strings = {
            "val n = readch ch; return;",
            "pause(ch); return;",
            "pkg::pause(ch); return;",
            "select { case readch ch: val n { } } return;",
            "writech ch, 1; return;",
            "val later = pause; later(ch); return;"})
    void aBodyThatMayWaitIsRefused(String body) {
        String label = "fnc pause(Channel<int> ch): void { val n = readch ch; return; }\n"
                + "pub fnc label(): void { val Channel<int> ch = Channel.new<int>(1); " + body + " }";
        build(label, HOLDS.replace("mut HttpExchange exchange", ""));
        refused(label, HOLDS);
    }

    @Test
    void theProofFollowsCallsThroughAThirdFile() {
        String label = "import fnc deep from \"./deep.atto\";\n"
                + "pub fnc label(mut HttpExchange exchange): void { exchange.param_at(\"n\", deep()); return; }";
        String holds = "import fnc deep from \"./deep.atto\";\npub fnc label(): void { deep(); return; }";
        String quick = "pub fnc deep(): int { return 1; }";
        String slow = "pub fnc deep(): int { val Channel<int> ch = Channel.new<int>(1); return readch ch; }";
        new IncrementalCompiler().compile(Map.of("deep.atto", quick, "label.atto", label, "main.atto", CALLER));
        new IncrementalCompiler().compile(Map.of("deep.atto", quick, "label.atto", holds, "main.atto", HOLDS));
        var sources = Map.of("deep.atto", slow, "label.atto", holds, "main.atto", HOLDS);
        var failure = assertThrows(SourceUnitDiagnosticException.class, () -> new IncrementalCompiler().compile(sources));
        assertEquals("main.atto", failure.unitId());
        assertTrue(failure.detail().contains("E_LOAN_SUSPEND"), failure::detail);
    }

    /** The signature stays the same, so the caller's file is not compiled again. Its loan must still be refused. */
    @Test
    void anUnchangedCallerIsRefusedOnceTheOtherFileStartsToWait() {
        String quick = "pub fnc label(): int { return 1; }";
        String slow = "pub fnc label(): int { val Channel<int> ch = Channel.new<int>(1); return readch ch; }";
        var compiler = new IncrementalCompiler();
        compiler.compile(Map.of("label.atto", quick, "main.atto", HOLDS));
        assertThrows(SourceUnitDiagnosticException.class,
                () -> compiler.compile(Map.of("label.atto", slow, "main.atto", HOLDS)));
        var again = compiler.compile(Map.of("label.atto", quick.replace("1", "2"), "main.atto", HOLDS));
        assertTrue(again.reused("main.atto"));
    }

    @Test
    void aFunctionThatKeepsTheExchangeStillNeedsTake() {
        var failure = assertThrows(RuntimeException.class, () -> build(
                "pub fnc label(mut HttpExchange exchange): void { val sent = exchange.respond(200, \"a/b\", \"c\"); return; }",
                CALLER));
        assertTrue(failure.getMessage().contains("E_OWNERSHIP"), failure::getMessage);
    }

    @Test
    void anUnrelatedLoanFollowsTheSameRule() {
        String caller = """
                import fnc label from "./label.atto";
                define class Foo as
                  pub run(): int { return label(); }
                end
                """;
        build("pub fnc label(): int { return 23; }", caller);
        refused("pub fnc label(): int { val Channel<int> ch = Channel.new<int>(1); return readch ch; }", caller);
    }
}
