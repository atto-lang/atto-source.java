package dev.oreslang.compiler;

/** Standalone host-reference replay of the actual pure helper. */
final class CheckedI32LiteralBoundsReplay {
    private static void check(Object input, Long expected) {
        Long actual = CheckedI32LiteralBounds.negatedMagnitude(input);
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError(input + ": " + actual + " != " + expected);
    }
    public static void main(String[] args) {
        int cases = 0;
        for (int n = Byte.MIN_VALUE; n <= Byte.MAX_VALUE; n++) {
            check((byte)n, n < 0 ? null : -(long)n); cases++;
        }
        for (int n = Short.MIN_VALUE; n <= Short.MAX_VALUE; n++) {
            check((short)n, n < 0 ? null : -(long)n); cases++;
        }
        for (long n : new long[]{Long.MIN_VALUE, -2147483648L, -1, 0, 1, 46340,
                Integer.MAX_VALUE, 2147483648L, 2147483649L, Long.MAX_VALUE}) {
            check(n, n >= 0 && n <= 2147483648L ? -n : null); cases++;
        }
        for (int n : new int[]{Integer.MIN_VALUE, -1, 0, 1, 46340, Integer.MAX_VALUE}) {
            check(n, n < 0 ? null : -(long)n); cases++;
        }
        for (Object n : new Object[]{null, true, '1', "1", 1.0, java.math.BigInteger.ONE}) {
            check(n, null); cases++;
        }
        System.out.println("CHECKED_I32_LITERAL_BOUNDS_HOST_PASS cases=" + cases);
    }
}
