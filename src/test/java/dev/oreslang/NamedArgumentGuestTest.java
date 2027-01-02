package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** Named arguments of ordinary functions (atto-spec chapter 03), run as guest programs. */
class NamedArgumentGuestTest {
    private static final String FUNCTIONS = """
            fnc sub(int a, int b): int { return a - b; }
            fnc nine(): int { return 9; }
            fnc say(int n): int { stdio.stdout.write(n); return n; }
            fnc put(int n, List<int> items): List<int> { return [n, items[0]]; }
            fnc two(List<int> a, List<int> b): int { return a[0] + b[0]; }
            fnc look(int n, borrow List<int> items): int { return n + items[0]; }
            fnc name(int a, string b): int { return a; }
            """;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private long run(String declarations, String body) throws Exception {
        String source = FUNCTIONS + declarations + "pub fnc main(): int { " + body + " }";
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
        try (Context context = Context.newBuilder("ores").out(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "named.ores").build()).asLong();
        }
    }

    @Test
    void labelsBindByNameInEitherSpelling() throws Exception {
        assertEquals(8, run("", "return sub(b: 1, a: 9);"));
        assertEquals(8, run("", "return sub(b = 1, a = 9);"));
        assertEquals(8, run("", "return sub(9, b: 1);"));
        assertEquals(74, run("", "const List<int> l = [4]; const r = put(items: l, n: 7); return r[0] * 10 + r[1];"));
        assertEquals(10, run("", "const List<int> l = [4]; return look(items: borrow! l, n: 1) + look(items: borrow! l, n: 1);"));
    }

    @Test
    void argumentsAreEvaluatedInSourceOrder() throws Exception {
        assertEquals(8, run("", "return sub(b: say(1), a: say(9));"));
        assertEquals("19", out.toString());
    }

    @Test
    void bareCallPreservesEffectsAndBorrowedLists() throws Exception {
        assertEquals(8, run("", "return sub b: say(1) a=say(9);"));
        assertEquals("19", out.toString());
        assertEquals(10, run("", "const List<int> l = [4]; return (look items: borrow! l n: 1) + (look items=borrow! l n=1);"));
        refused("const List<int> l = [4]; return two b: l a: l;", "E_MOVED");
    }

    @Test
    void valuesInsideLabelsAreSeenByEveryPass() throws Exception {
        // `nine` is used, and `k` captured, only inside a label.
        assertEquals(8, run("define class C as\n pub mtd go(): int { return sub(b: 1, a: nine()); }\nend\n",
                "const c = new C(); return c.go();"));
        assertEquals(8, run("", "const int k = 9; val f = || -> sub(b: 1, a: k); return f();"));
    }

    private static void refused(String body, String reason) {
        String message = String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(
                        FUNCTIONS + "pub fnc main(): int { " + body + " }"))), body).getMessage());
        assertTrue(message.contains(reason), message);
    }

    @Test
    void wrongLabelsAndUnsupportedCalleesAreRefused() {
        refused("return sub(c: 1, a: 9);", "unknown named argument 'c'");
        refused("return sub(a: 1, a: 9);", "duplicate named argument 'a'");
        refused("return sub(9, a: 1);", "'a'");
        refused("return sub(a: 9);", "'sub' takes 2 argument(s), got 1");
        refused("return name(b: 1, a: 9);", "expected STRING");
        refused("const List<int> l = [4]; return two(b: l, a: l);", "E_MOVED");
        refused("val f = |int a, int b| -> a - b; return f(b: 1, a: 9);", "NAMED_CALL_BINDING_UNSUPPORTED");
    }
}
