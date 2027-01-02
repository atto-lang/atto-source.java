package dev.oreslang.runtime;

/**
 * Checked {@code int} arithmetic for directly compiled programs. Overflow is an
 * ordinary guest error, which {@code try/catch} can catch, and never a host
 * {@link ArithmeticException}. The evaluator raises the same errors.
 */
public final class GuestIntegerArithmetic {
    private GuestIntegerArithmetic() { }

    public static long add(long left, long right) {
        long sum = left + right;
        // Overflow exactly when both operands have the sign that the sum lacks.
        if (((left ^ sum) & (right ^ sum)) < 0) throw overflow();
        return sum;
    }

    public static long subtract(long left, long right) {
        long difference = left - right;
        // Overflow needs operands of different sign and a result unlike the left one.
        if (((left ^ right) & (left ^ difference)) < 0) throw overflow();
        return difference;
    }

    public static long multiply(long left, long right) {
        try { return Math.multiplyExact(left, right); }
        catch (ArithmeticException overflow) { throw overflow(); }
    }

    public static long negate(long value) {
        if (value == Long.MIN_VALUE) throw overflow();
        return -value;
    }

    private static GuestOrdinaryThrow overflow() {
        return GuestOrdinaryThrow.signal(GuestErrorValue.arithmeticOverflow());
    }
}
