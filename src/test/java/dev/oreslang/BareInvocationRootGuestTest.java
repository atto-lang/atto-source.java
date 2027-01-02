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
        try (Context ctx = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            // Bare calls belong to strict Atto, so run the strictly checked program.
            var program = OresCompiler.parseAndTypeCheckStrictAtto(source(body));
            try (var lease = OresLanguage.openPrecheckedProgram(
                    "bare-invocation.atto", source(body), program)) {
                return ctx.eval(Source.newBuilder(OresLanguage.ID, source(body), "bare-invocation.atto")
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
}
