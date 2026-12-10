package dev.oreslang.compiler;

/** Pure literal folding and guarded positive power-of-two multiplication. */
final class CheckedI32ScalarRewrite {
    private CheckedI32ScalarRewrite() {}
    private static boolean fits(long x) {
        return x >= Integer.MIN_VALUE && x <= Integer.MAX_VALUE;
    }
    static Integer fold(String op, long a, long b) {
        if (!fits(a) || !fits(b) || op == null) return null;
        long value = switch (op) {
            case "+" -> a+b;
            case "-" -> a-b;
            case "*" -> a*b;
            default -> Long.MIN_VALUE;
        };
        return fits(value) ? (int)value : null;
    }
    /** Return shift distance or -1 to retain multiplication. */
    static int shift(long lo, long hi, long factor) {
        if (!fits(lo) || !fits(hi) || lo>hi || factor<1 || factor>Integer.MAX_VALUE
                || (factor & (factor-1))!=0) return -1;
        if (!fits(lo*factor) || !fits(hi*factor)) return -1;
        return Long.numberOfTrailingZeros(factor);
    }
}
