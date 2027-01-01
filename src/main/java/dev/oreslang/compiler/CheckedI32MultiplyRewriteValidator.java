package dev.oreslang.compiler;

/** Conservative validation for (a*b)*c -> a*(b*c), on already evaluated pure i32 values. */
final class CheckedI32MultiplyRewriteValidator {
    private CheckedI32MultiplyRewriteValidator() {}
    enum Decision { PROVEN, KEEP_ORIGINAL }
    record Bounds(long lo, long hi) {
        Bounds {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw new IllegalArgumentException("invalid i32 interval");
        }
    }
    private static Bounds product(Bounds a, Bounds b) {
        long p=a.lo*b.lo, q=a.lo*b.hi, r=a.hi*b.lo, s=a.hi*b.hi;
        long lo=Math.min(Math.min(p,q),Math.min(r,s));
        long hi=Math.max(Math.max(p,q),Math.max(r,s));
        return lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE ? null : new Bounds(lo,hi);
    }
    static Decision validate(Bounds a, Bounds b, Bounds c, boolean pureTotalOperands) {
        if (!pureTotalOperands || a==null || b==null || c==null) return Decision.KEEP_ORIGINAL;
        Bounds ab=product(a,b), bc=product(b,c);
        // Do not multiply widened, potentially overflowing intermediate intervals by c.
        if (ab==null || bc==null) return Decision.KEEP_ORIGINAL;
        return product(ab,c)!=null && product(a,bc)!=null ? Decision.PROVEN : Decision.KEEP_ORIGINAL;
    }
}
