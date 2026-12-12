package dev.oreslang.compiler;

/** Narrow translation-validation kernel for already evaluated, pure i32 SSA operands.
 * A rejection means keep the original checked expression, not a compilation error.
 */
final class CheckedI32ReassociationValidator {
    private CheckedI32ReassociationValidator() {}
    enum Decision { PROVEN, KEEP_ORIGINAL }
    record Bounds(long lo, long hi) {
        Bounds {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw new IllegalArgumentException("invalid i32 interval");
        }
    }
    private static boolean fits(long lo, long hi) {
        return lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE;
    }
    static Decision validate(Bounds a, Bounds b, Bounds c, boolean pureTotalOperands) {
        if (!pureTotalOperands || a == null || b == null || c == null)
            return Decision.KEEP_ORIGINAL;
        return fits(a.lo+b.lo,a.hi+b.hi)
            && fits(b.lo+c.lo,b.hi+c.hi)
            && fits(a.lo+b.lo+c.lo,a.hi+b.hi+c.hi)
            ? Decision.PROVEN : Decision.KEEP_ORIGINAL;
    }
}
