package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * `set local <- value` where the value is computed. An operator result is fresh,
 * so there is no named source to retire; naming a non-Copy source still fails.
 */
final class SetArrowComputedValueGuestTest {
    private static String program(String body) {
        return "define class Cell as pub let int value = 1; end pub fnc main(): int { " + body + " }";
    }

    @Test
    void computedValuesRunAsActualGuests() throws Exception {
        for (String body : new String[]{
                // core/mem.atto: unchecked shift
                "let int x = 21; set x <- x <<< 1; return x;",
                // std/zorde.atto: arithmetic below a unary minus
                "let int x = 5; set x <- (-x - 1) * 2 + 1; return x + 53;",
                // alloc/text_fmt.atto: string concatenation
                "let string s = \"a\"; set s <- s + \"bc\"; return s eq \"abc\" ? 42 : 1;",
                "let string s = \"a\"; set s <- \"b\"; return s eq \"b\" ? 42 : 1;",
                "let string s = \"a\"; let string t = \"b\"; set s <- t; return s eq \"b\" ? 42 : 1;",
                "let int x = 42; set x <- -x; set x <- -x; return x;",
                // alloc/set.atto guest: sealed Integer functions return plain integers
                "let int x = 85; set x <- Integer.rem(x, 43); return x;",
                "let int x = -42; set x <- Integer.abs(x); return Integer.rem(x, 100);",
                "let bool b = true; val int n = 3; set b <- n > 4; return b ? 1 : 42;",
                "let bool b = false; set b <- !b; return b ? 42 : 1;",
                "let int s = 36; for (let int i = 0; i < 4; set i <- i + 1) { set s <- s + i; } return s;"}) {
            String source = program(body);
            assertNotNull(OresCompiler.parseAndTypeCheck(source), body);
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                        "set-arrow-computed.atto").build()).asLong(), body);
            }
        }
    }

    @Test
    void uncheckedTransfersAndInvalidTargetsStillFail() {
        for (String body : new String[]{
                "let Cell a = new Cell(); let Cell b = new Cell(); set a <- b; let c = take! a; return c.value;",
                "let int x = 1; set x <- x > 0; return 0;",
                "let int x = 1; set x <- \"b\"; return 0;",
                "val int x = 1; set x <- x + 1; return x;",
                "let string s = \"a\"; set s <- Integer.rem(5, 3); return 0;",
                "set missing <- 1 + 1; return 0;"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(program(body)), body);
        }
    }

    private static final String CHAIN = """
            pub define class Look as
              pub get(int i): int { return i; }
            end
            pub define class Chain as
              let mut Array<int> next = new Array<int>();
              let mut Array<bool> live = new Array<bool>();
              let mut Array<string> names = new Array<string>();
              let mut Array<Look> looks = new Array<Look>();
              let Look look = new Look();
              pub constructor() {
                self.next.add(1); self.next.add(2); self.next.add(42);
                self.live.add(false); self.live.add(true); self.names.add("a");
              }
              pub walk(): int {
                let int at = 0;
                let bool ok = false;
                for (let int i = 0; i < 3; set i <- i + 1) { set at <- self.next.get(at); }
                set ok <- self.live.get(1);
                let int seen = 0;
                set seen <- self.look.get(4);
                return ok && seen == 4 && self.next.size == 3 && self.next.get(0) == 1 ? at : 1;
              }
              %s
            end
            pub fnc main(): int { let Chain c = new Chain(); return c.walk(); }
            """;

    @Test
    void primitiveElementReadsFromFieldsRunAsGuests() throws Exception {
        String source = CHAIN.formatted("");
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "set-arrow-element.atto").build()).asLong());
        }
    }

    @Test
    void aUserClassNamedIntegerIsNotTheBuiltIn() {
        String source = "define class Cell as pub let int value = 1; end "
                + "define class Integer as let Cell held = new Cell(); pub rem(int a, int b): Cell { return self.held; } end "
                + "pub fnc main(): int { let Integer Integer = new Integer(); let Cell c = new Cell(); "
                + "set c <- Integer.rem(1, 2); return c.value; }";
        assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test
    void nonPrimitiveElementReadsStillNeedAProof() {
        assertNotNull(OresCompiler.parseAndTypeCheck(CHAIN.formatted(
                "pub name(): string { let string s = \"\"; set s <- self.names.get(0); return s; }")));
        String method = "pub bad(): int { let Look look = new Look(); set look <- self.looks.get(0); return 0; }";
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> OresCompiler.parseAndTypeCheck(CHAIN.formatted(method)));
        assertTrue(String.valueOf(failure.getMessage()).contains("E_COPY_GRAPH_UNPROVEN"), failure.getMessage());
    }
}
