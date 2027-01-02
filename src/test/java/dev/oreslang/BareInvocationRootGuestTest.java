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

    @Test void namedActorCallsRespectLexicalScope() {
        String actor = """
            define actor Counter as
                pub combine(int a, int b): bool { return a>b; }
                pub read(int a): bool { return combine%s
                }
            end
            pub fnc main(): int { return 42; }
            """;
        for (String args : List.of("(b: 2, a: a);", " b=2 :a")) {
            OresCompiler.parseAndTypeCheckStrictAtto(actor.formatted(args));
        }
        var duplicate = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(actor.formatted(" a=2 :a")));
        assertTrue(duplicate.getMessage().contains("duplicate binding"));
        String external = """
            fnc combine(int a, int b): int { return a*10+b; }
            define actor Counter as
                pub read(int a): int { return combine b=2 :a
                }
            end
            pub fnc main(): int { return 42; }
            """;
        // Actors may now call ordinary functions in their own source file.
        OresCompiler.parseAndTypeCheckStrictAtto(external);
        OresCompiler.parseAndTypeCheckStrictAtto(external.replace("combine b=2 :a", "combine(b=2, :a);"));
    }

    @Test void groupedPunsPreserveGenericParameterOrder() {
        assertEquals(42, runSource("""
            fnc pick<T,U>(T first, U second): U { return second; }
            pub fnc main(): int {
                val first="api.com"; val second=true;
                if ((pick :second :first)) { return 42; }
                return 0;
            }
            """));
    }

    @Test void genericAndConstructorBindings() {
        assertEquals(42, runSource("""
            fnc identity<T>(T value): T { return value; }
            pub fnc main(): int { val value=42; return identity :value
            }
            """));
        assertEquals(42, runSource("""
            define class Counter as
                final int offset;
                constructor(int start) { self.offset=start; }
                pub read(): int { return self.offset; }
            end
            pub fnc main(): int {
                val c=Counter::new start=42
                return c.read();
            }
            """));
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

    @Test void namedBindingDiagnostics() {
        for (String[] invalid : List.of(
                new String[]{"combine a=4 c: 2", "E_NAMED_UNKNOWN"},
                new String[]{"combine :a :b c: 2", "E_NAMED_UNKNOWN"},
                new String[]{"combine :a a=2 :b", "E_NAMED_DUPLICATE"},
                new String[]{"combine a: 4 a=2", "E_NAMED_DUPLICATE"},
                new String[]{"combine a=4", "E_NAMED_MISSING"},
                new String[]{"combine :a b=", "E_NAMED_MISSING"},
                new String[]{"combine a=4 2", "E_NAMED_ORDER"},
                new String[]{"combine a=4, 2", "E_NAMED_ORDER"},
                new String[]{"combine(a=4, 2);", "E_NAMED_ORDER"})) {
            String text = source("val a=4; val b=2; return " + invalid[0] + "\n");
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(text), invalid[0]);
            assertTrue(error.getMessage().contains(invalid[1]), invalid[0] + " " + error.getMessage());
        }
    }

    @Test void positionalAndNestedCallGuests() {
        String prefix = """
                fnc combine(int a, int b): int { return a*10+b; }
                fnc getA(): int { return 4; }
                pub fnc main(): int { val a=4; val b=2;
                """;
        for (String call : List.of("combine a :b", "combine getA() b: 2", "combine a - 1 + 1 b=2",
                "combine (combine a: 0 b=4) :b", "combine a: (combine a: 0 b=4) :b"))
            assertEquals(42L, runSource(prefix + "return " + call + "\n}"), call);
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
