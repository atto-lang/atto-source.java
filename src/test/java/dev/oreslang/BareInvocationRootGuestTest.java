package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Execute the actual checked Java/Truffle guest, not a parser surrogate. */
final class BareInvocationRootGuestTest {
    private static String source(String body) {
        return "fnc combine(a: int,b: int): int { return a*10+b; } pub fnc main(): int { " + body + " }";
    }

    private long run(String body) {
        return runSource(source(body));
    }

    private long runSource(String text) {
        try (Context ctx = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            // Bare calls belong to strict Atto, so run the strictly checked program.
            var program = OresCompiler.parseAndTypeCheckStrictAtto(text);
            try (var lease = OresLanguage.openPrecheckedProgram(
                    "bare-invocation.atto", text, program)) {
                return ctx.eval(Source.newBuilder(OresLanguage.ID, text, "bare-invocation.atto")
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
            }
        }
    }

    @Test void pairedGuestExecution() {
        for (String[] pair : List.of(
                new String[]{"return combine(4,2);", "return combine 4,2;"},
                new String[]{"return combine(4,2);", "return combine\n4,\n2;"},
                new String[]{"return combine(4,2);", "return (combine 4,2);"},
                new String[]{"return combine(4,1)+1;", "return (combine 4,1)+1;"},
                new String[]{"val x = combine(4,2); return x;", "val x = combine 4,2; return x;"},
                new String[]{"return combine(4,2);", "return combine /* ; */ 4,2;"},
                new String[]{"return combine(4,2);", "return combine 4, /* ; */ 2;"})) {
            assertEquals(42L, run(pair[0]), pair[0]);
            assertEquals(42L, run(pair[1]), pair[1]);
        }
    }

    @Test void malformedGuestRequiresSyntaxRejection() {
        assertEquals(42L, run("return combine(4,2);"));
        for (String bad : List.of("return combine 4,2", "return combine 4,2 /* ; */",
                                   "return combine 4,2\nreturn 0;")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> run(bad), bad);
            assertTrue(error.getMessage().contains("E_BARE_CALL_TERMINATOR"), error::getMessage);
        }
    }

    @Test void namedRootGuests() {
        for (String body : List.of("return combine b=2 a: 4\n",
                "return combine a: combine(0,1) + 3 b=2;",
                "val a=4; val b=2; return combine :b :a\n",
                "val b=2; val n = combine :b a=4\nreturn n;"))
            assertEquals(42L, run(body), body);
    }

    @Test void stringAndPairShorthand() {
        String prefix = """
                fnc connect(string host, int port): int {
                    if (host == "api.com") { return port; } return 0;
                }
                pub fnc main(): int {
                    val host = "api.com"; val port = 443;
                """;
        for (String call : List.of("connect host=\"api.com\" port=443",
                "connect :host port: 443", "connect :host :port", "connect(:host, :port);"))
            assertEquals(443L, runSource(prefix + "return " + call + "\n}"), call);
        assertEquals(42L, run("const y = a := 4; const x = b := 2; return combine :y :x\n"));
    }
}
