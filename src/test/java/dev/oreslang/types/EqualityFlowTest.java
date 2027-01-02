package dev.oreslang.types;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static dev.oreslang.types.RefinementProofs.Interval;
import static org.junit.jupiter.api.Assertions.*;

final class EqualityFlowTest {
    private static final String PRELUDE =
            "define dimension Time; define unit Second: Time; type Bounded = int where self >= 1 and self <= 42; ";
    private static String program(String body) {
        return PRELUDE + "fnc f(int x, int y) -> int { " + body
                + " } pub fnc main() -> int { return f(1,1); }";
    }

    @Test void equalityCarriesBothExclusionsInBothDirections() {
        for (String body : new String[]{
                "if x != 0 && x == y { return Integer.div_trunc(42,y); } return 0;",
                "if x != 0 && y == x { return Integer.div_trunc(42,y); } return 0;",
                "if x == 0 || x != y { return 0; } return Integer.div_trunc(42,y);",
                "if x != 0 && y != -1 && y == x { return Integer.div_trunc(-9223372036854775808,y); } return 0;"})
            assertNotNull(TypeChecker.check(Parser.parseVerifiedStrictI64(program(body))));
    }

    @Test void factsCannotEscapeTheEqualityEdgeOrASubsequentWrite() {
        for (String body : new String[]{
                "if x != 0 && x != y { return Integer.div_trunc(42,y); } return 0;",
                "if x != 0 || x == y { return Integer.div_trunc(42,y); } return 0;",
                "if x != 0 && x == y { return Integer.div_trunc(-9223372036854775808,y); } return 0;",
                "let int d = y; if x != 0 && x == d { set d <- 0; return Integer.div_trunc(42,d); } return 0;"}) {
            var failure = assertThrows(IllegalArgumentException.class, () -> Parser.parseVerifiedStrictI64(program(body)));
            assertTrue(failure.getMessage().contains("E_VERIFY_UNPROVEN:"),failure::getMessage);
        }
    }

    @Test void nonemptyIntersectionsAreExactAndEmptyOnesRemainConservative() {
        var intervals = new java.util.ArrayList<Interval>();
        for (int low=-3; low<=3; low++) for (int high=low; high<=3; high++)
            for (int mask=0; mask<4; mask++) {
                try { intervals.add(new Interval(low,high,mask)); }
                catch (IllegalArgumentException empty) { assertEquals("empty refinement interval", empty.getMessage()); }
            }
        for (Interval left : intervals) for (Interval right : intervals) {
            Interval narrowed = left.whenEqual(right);
            boolean shared = false;
            for (int n=-3; n<=3; n++) shared |= left.has(n) && right.has(n);
            if (!shared) assertEquals(left,narrowed);
            else for (int n=-3; n<=3; n++) assertEquals(left.has(n) && right.has(n),narrowed.has(n));
        }
    }
}
