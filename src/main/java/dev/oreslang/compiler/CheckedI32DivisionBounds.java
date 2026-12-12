package dev.oreslang.compiler;

/** Static division admission candidate. Does not authorize a backend's trap policy. */
record CheckedI32DivisionBounds(long lo, long hi) {
    static CheckedI32DivisionBounds divide(long al, long ah, long bl, long bh) {
        if (al < Integer.MIN_VALUE || ah > Integer.MAX_VALUE || al > ah
                || bl < Integer.MIN_VALUE || bh > Integer.MAX_VALUE || bl > bh)
            throw new IllegalArgumentException("invalid i32 interval");
        if (bl <= 0 && bh >= 0) throw new IllegalArgumentException("possible zero divisor");
        if (al == Integer.MIN_VALUE && bl <= -1 && bh >= -1)
            throw new IllegalArgumentException("possible signed division overflow");
        long p = al / bl, q = al / bh, r = ah / bl, s = ah / bh;
        return new CheckedI32DivisionBounds(Math.min(Math.min(p,q),Math.min(r,s)),
                Math.max(Math.max(p,q),Math.max(r,s)));
    }
}
