package dev.oreslang.compiler;

/** Pure i32 interval domain. Empty denotes no concrete values, not unknown.
 *  Not yet wired into compiler control flow: callers must preserve type/effect checks. */
record CheckedI32IntervalDomain(long lo, long hi) {
    static final CheckedI32IntervalDomain EMPTY = new CheckedI32IntervalDomain(1, 0);
    static final CheckedI32IntervalDomain FULL = new CheckedI32IntervalDomain(Integer.MIN_VALUE, Integer.MAX_VALUE);
    CheckedI32IntervalDomain {
        if (lo > hi) { lo = 1; hi = 0; }
        else if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE)
            throw new IllegalArgumentException("interval outside i32");
    }
    boolean empty() { return lo > hi; }
    boolean contains(long x) { return !empty() && lo <= x && x <= hi; }
    CheckedI32IntervalDomain intersect(CheckedI32IntervalDomain b) {
        return empty() || b.empty() ? EMPTY : new CheckedI32IntervalDomain(Math.max(lo,b.lo), Math.min(hi,b.hi));
    }
    CheckedI32IntervalDomain hull(CheckedI32IntervalDomain b) {
        if (empty()) return b;
        if (b.empty()) return this;
        return new CheckedI32IntervalDomain(Math.min(lo,b.lo), Math.max(hi,b.hi));
    }
    enum Compare { LT, LE, GT, GE, EQ, NE;
        Compare negate() { return switch(this) { case LT -> GE; case LE -> GT; case GT -> LE; case GE -> LT; case EQ -> NE; case NE -> EQ; }; }
    }
    CheckedI32IntervalDomain refine(Compare op, int k, boolean truth) {
        java.util.Objects.requireNonNull(op);
        if (empty()) return EMPTY;
        if (!truth) op = op.negate();
        long a = lo, b = hi, bound = k;
        switch(op) {
            case LT -> b = Math.min(b, bound - 1);
            case LE -> b = Math.min(b, bound);
            case GT -> a = Math.max(a, bound + 1);
            case GE -> a = Math.max(a, bound);
            case EQ -> { a = Math.max(a, bound); b = Math.min(b, bound); }
            case NE -> { if (a == bound) a++; if (b == bound) b--; }
        }
        return new CheckedI32IntervalDomain(a,b);
    }
}
