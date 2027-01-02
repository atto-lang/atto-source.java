package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Module members are private unless exported (atto-spec 01). */
final class PrivateModuleFunctionTest {
    private static final String OPS = """
            define module ops as
              fnc hidden(int x): int { return x + 1; }
              pub fnc shown(int x): int { return hidden(x); }
              pub fnc pick(): (fnc(int) => int) { return hidden; }
            end
            """;

    private static int run(String source, ByteArrayOutputStream out) throws Exception {
        try (Context context = Context.newBuilder("ores").out(out).err(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "private.atto").build()).asInt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return ops.hidden(41);",
            "return hidden(41);",
            "const (fnc(int) => int) f = ops.hidden; return f(41);",
            "const (fnc(int) => int) f = hidden; return f(41);",
    })
    void outsideUseIsRejectedBeforeGuestCodeRuns(String body) {
        var out = new ByteArrayOutputStream();
        var failure = assertThrows(PolyglotException.class,
                () -> run(OPS + "pub fnc main(): int { print(\"ran\"); " + body + " }", out));
        assertTrue(failure.getMessage().contains("module 'ops' does not export 'hidden'"), failure.getMessage());
        assertEquals("", out.toString(), "guest code must not run");
    }

    @Test
    void aSiblingModuleCannotReachIt() {
        var out = new ByteArrayOutputStream();
        for (String call : new String[] {"ops.hidden(x)", "hidden(x)"}) {
            var failure = assertThrows(PolyglotException.class, () -> run(OPS + """
                    define module other as
                      pub fnc go(int x): int { return %s; }
                    end
                    pub fnc main(): int { return other.go(41); }
                    """.formatted(call), out));
            assertTrue(failure.getMessage().contains("does not export 'hidden'"), failure.getMessage());
        }
    }

    @Test
    void theDeclaringModuleUsesTheBareName() throws Exception {
        assertEquals(42, run(OPS + "pub fnc main(): int { return ops.shown(41); }", new ByteArrayOutputStream()));
        assertEquals(42, run(OPS + "pub fnc main(): int { const f = ops.pick(); return f(41); }", new ByteArrayOutputStream()));
        var failure = assertThrows(PolyglotException.class, () -> run("""
                define module ops as
                  fnc hidden(int x): int { return x + 1; }
                  pub fnc shown(int x): int { return ops.hidden(x); }
                end
                pub fnc main(): int { return ops.shown(41); }
                """, new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains("without the prefix"), failure.getMessage());
    }

    @Test
    void fileRootHelpersStayReachable() throws Exception {
        assertEquals(42, run("""
                fnc helper(int x): int { return x + 1; }
                define module ops as
                  pub fnc shown(int x): int { return helper(x); }
                end
                pub fnc main(): int { return pkg::helper(0) + ops.shown(40); }
                """, new ByteArrayOutputStream()));
    }
}
