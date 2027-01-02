package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import java.util.function.LongBinaryOperator;
import org.junit.jupiter.api.Test;

final class GuestIntegerArithmeticTest {
    /** Same value as the exact host operation, and a guest error exactly where that one fails. */
    private static void same(String name, LongBinaryOperator guest, LongBinaryOperator host, long a, long b) {
        Long expected;
        try { expected = host.applyAsLong(a, b); }
        catch (ArithmeticException e) { expected = null; }
        Long actual;
        try { actual = guest.applyAsLong(a, b); }
        catch (GuestOrdinaryThrow e) {
            actual = null;
            assertEquals(GuestErrorValue.arithmeticOverflow().nominalType(),
                e.error().nominalType(), name + " " + a + " " + b);
        }
        assertEquals(expected, actual, name + " " + a + " " + b);
    }

    private static void all(long a, long b) {
        same("add", GuestIntegerArithmetic::add, Math::addExact, a, b);
        same("subtract", GuestIntegerArithmetic::subtract, Math::subtractExact, a, b);
        same("multiply", GuestIntegerArithmetic::multiply, Math::multiplyExact, a, b);
        same("negate", (x, y) -> GuestIntegerArithmetic.negate(x), (x, y) -> Math.negateExact(x), a, b);
    }

    @Test
    void matchesExactHostArithmeticAtBoundariesAndOnRandomOperands() {
        long[] edges = {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MIN_VALUE / 2, -2, -1, 0, 1, 2,
            Long.MAX_VALUE / 2, Long.MAX_VALUE / 2 + 1, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        for (long a : edges) for (long b : edges) all(a, b);
        Random random = new Random(20261231);
        for (int i = 0; i < 200_000; i++) all(random.nextLong() >> random.nextInt(64), random.nextLong() >> random.nextInt(64));
    }
}
