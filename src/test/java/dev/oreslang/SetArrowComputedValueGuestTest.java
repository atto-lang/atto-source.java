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
                "let string s = \"ab\"; set s <- s.replace_literal(\"a\", \"\"); return s eq \"b\" ? 42 : 1;",
                // alloc/text_fmt.atto: string concatenation
                "let string s = \"a\"; set s <- s + \"bc\"; return s eq \"abc\" ? 42 : 1;",
                "let string s = \"a\"; set s <- \"b\"; return s eq \"b\" ? 42 : 1;",
                "let int x = 42; set x <- -x; set x <- -x; return x;",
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
                "let string s = \"a\"; let string t = \"b\"; set s <- t; return 0;",
                "let Cell a = new Cell(); let Cell b = new Cell(); set a <- b; return b.value;",
                "let int x = 1; set x <- x > 0; return 0;",
                "let int x = 1; set x <- \"b\"; return 0;",
                "val int x = 1; set x <- x + 1; return x;",
                "set missing <- 1 + 1; return 0;"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(program(body)), body);
        }
    }
}
