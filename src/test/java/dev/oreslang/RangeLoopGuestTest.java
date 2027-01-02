package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code for x in a..b} and {@code a..=b} (atto-spec chapter 23), run as guest programs. */
class RangeLoopGuestTest {
    private static long run(String body) throws Exception {
        String source = "pub fnc main(): int { let int sum = 0; " + body + " return sum; }";
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "range.ores").build()).asLong();
        }
    }

    private static String rejected(String body) {
        String source = "pub fnc main(): int { let int sum = 0; " + body + " return sum; }";
        return String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(source))), body).getMessage());
    }

    @Test
    void visitsTheSpecifiedValues() throws Exception {
        assertEquals(1234, run("for id in 1..5 { set sum <- sum * 10 + id; }"));
        assertEquals(12345, run("for id in 1..=5 { set sum <- sum * 10 + id; }"));
        assertEquals(1234, run("for id in 1..5 do set sum <- sum * 10 + id; done"));
        assertEquals(6, run("for const id of 1..4 { set sum <- sum + id; }"));
        assertEquals(6, run("for (const id of 1..4) { set sum <- sum + id; }"));
        assertEquals(-3, run("for id in -2..1 { set sum <- sum + id; }"));
    }

    @Test
    void emptyAndDescendingRangesDoNothing() throws Exception {
        for (String range : new String[] {"5..1", "5..=1", "9..9"}) {
            assertEquals(0, run("for id in " + range + " { set sum <- sum + 1; }"), range);
        }
        assertEquals(9, run("for id in 9..=9 { set sum <- sum + id; }"));
    }

    @Test
    void theLargestIntDoesNotOverflow() throws Exception {
        String max = "9223372036854775807";
        assertEquals(2, run("for id in 9223372036854775806..=" + max + " { set sum <- sum + 1; }"));
        assertEquals(1, run("for id in 9223372036854775806.." + max + " { set sum <- sum + 1; }"));
    }

    @Test
    void boundsAreEvaluatedOnceLeftToRightAndBindBelowArithmetic() throws Exception {
        assertEquals(14, run("let int n = 4; for id in n - 2..=n + 1 { set n <- 100; set sum <- sum + id; }"));
        String source = """
                fnc note(int digit, int result): int { stdio.stdout.write(digit); return result; }
                pub fnc main(): int {
                  let int passes = 0;
                  for id in note(1, 0)..note(2, 3) { set passes <- passes + 1; }
                  return passes;
                }
                """;
        var out = new java.io.ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").out(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            assertEquals(3, context.eval(Source.newBuilder("ores", source, "once.ores").build()).asLong());
        }
        assertEquals("12", out.toString());
    }

    @Test
    void breakContinueShadowingAndNestingWork() throws Exception {
        assertEquals(4, run("for id in 1..=5 { do if id eq 2 then continue; fi do if id eq 4 then break; fi set sum <- sum + id; }"));
        assertEquals(16, run("for id in 1..3 { for other in id..=3 { set sum <- sum + id * other; } }"));
        assertEquals(6, run("for id in 0..3 { const int id2 = id + 1; set sum <- sum + id2; }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for id in 1..3..5 { }", "for id in 1..true { }", "for id in 1.5..3.0 { }", "for id in \"a\"..\"c\" { }",
            "for id in 1..3 { set id <- 4; }", "const r = 1..3;", "for id in (1..3) { }", "for id in true ? 1..3 : 1..4 { }"})
    void refusesWhatIsNotAnIntRange(String body) {
        rejected(body);
    }

    @Test
    void saysWhyARangeIsRefused() {
        assertTrue(rejected("for id in 1..3..5 { }").contains("non_associative_range"));
        assertTrue(rejected("const r = 1..3;").contains("only as the iterable of a 'for' loop"));
    }
}
