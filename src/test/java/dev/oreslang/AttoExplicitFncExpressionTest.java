package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class AttoExplicitFncExpressionTest {
    private static String program(String body) {
        return "pub fnc main(): void { " + body + " return; }";
    }

    private static void executes42(String source, int version) throws Exception {
        Ast.Program checked = OresCompiler.parseAndTypeCheckVersionedAtto(source, version);
        String id = "explicit-fnc-" + version + ".atto";
        var out = new ByteArrayOutputStream();
        var guest = Source.newBuilder(OresLanguage.ID, source, id)
                .mimeType(OresLanguage.MIME_TYPE).buildLiteral();
        try (var ctx = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build();
             var lease = OresLanguage.openPrecheckedProgram(id, source, checked)) {
            ctx.eval(guest);
        }
        assertEquals("42", out.toString(StandardCharsets.UTF_8).trim());
    }

    @Test void typedAnonymousAndPipeBodiesExecute() throws Exception {
        for (int edition : new int[] {1, 2}) {
            for (String head : new String[] {
                    "fnc(int x): int -> x + 1",
                    "|int x|: int -> x + 1",
                    "fnc(int x, int y): int -> x + y"
            }) {
                executes42(program("const f = " + head + "; stdio.println(f("
                        + (head.contains("int y") ? "19,23" : "41") + "));"), edition);
            }
            executes42(program("const f = fnc(): int -> 42; stdio.println(f());"), edition);
        }
    }

    @Test void namedFreeAndStaticExpressionBodiesExecute() throws Exception {
        for (int edition : new int[] {1, 2}) {
            executes42("fnc answer(int x): int -> x + 1;\n"
                    + program("stdio.println(answer(41));"), edition);
            executes42("define class Example as\n"
                    + "  pub static fnc answer(int x): int -> x + 1;\nend\n"
                    + program("stdio.println(Example.answer(41));"), edition);
        }
    }

    @Test void unmarkedAndMalformedHeadsRejectBeforeGuest() {
        for (int edition : new int[] {1, 2}) {
            for (String head : new String[] {
                    "(int x): int -> x", "(int x) -> x",
                    "fnc(int x) -> x", "fnc(int x, int x): int -> x",
                    "fnc(int x): int -> { return x; }"
            }) {
                assertThrows(IllegalArgumentException.class,
                        () -> Parser.parseVersionedAtto(program("const f = " + head + ";"), edition), head);
            }
            assertThrows(IllegalArgumentException.class, () ->
                    OresCompiler.parseAndTypeCheckVersionedAtto(
                            program("const f = fnc(int x): bool -> x; stdio.println(f(41));"), edition));
            assertThrows(IllegalArgumentException.class, () ->
                    Parser.parseVersionedAtto("fnc f(): int -> 42\n" + program(""), edition));
        }
    }
}
