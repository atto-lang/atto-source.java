package dev.oreslang.compiler;

/** Pure interval transfer; empty is distinct from an unknown full interval. */
record CheckedI32Interval(long lo, long hi, boolean reachable) {
    CheckedI32Interval {
        if (reachable ? lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi
                      : lo != 0 || hi != -1)
            throw new IllegalArgumentException("invalid interval");
    }
    static CheckedI32Interval of(long lo, long hi) {
        return lo > hi ? bottom() : new CheckedI32Interval(lo, hi, true);
    }
    static CheckedI32Interval bottom() { return new CheckedI32Interval(0, -1, false); }
    CheckedI32Interval join(CheckedI32Interval other) {
        if (!reachable) return other;
        if (!other.reachable) return this;
        return of(Math.min(lo, other.lo), Math.max(hi, other.hi));
    }
    boolean contains(long x) { return reachable && lo <= x && x <= hi; }
    CheckedI32Interval intersect(CheckedI32Interval other) {
        if (!reachable || !other.reachable) return bottom();
        return of(Math.max(lo, other.lo), Math.min(hi, other.hi));
    }
    CheckedI32Interval refine(String op, long k, boolean truth) {
        if (k < Integer.MIN_VALUE || k > Integer.MAX_VALUE)
            throw new IllegalArgumentException("bound outside i32");
        if (!reachable) return this;
        String relation = switch (op) {
            case "==" -> "eq"; case "!=" -> "neq"; default -> op;
        };
        if (!truth) relation = switch (relation) {
            case "<" -> ">="; case "<=" -> ">";
            case ">" -> "<="; case ">=" -> "<";
            case "eq" -> "neq"; case "neq" -> "eq"; default -> "";
        };
        return switch (relation) {
            case "<" -> of(lo, Math.min(hi, k - 1));
            case "<=" -> of(lo, Math.min(hi, k));
            case ">" -> of(Math.max(lo, k + 1), hi);
            case ">=" -> of(Math.max(lo, k), hi);
            case "eq" -> of(Math.max(lo, k), Math.min(hi, k));
            case "neq" -> of(lo == k ? lo + 1 : lo, hi == k ? hi - 1 : hi);
            default -> this;
        };
    }
}
