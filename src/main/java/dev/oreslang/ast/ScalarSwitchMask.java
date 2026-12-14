package dev.oreslang.ast;

/** Immutable compiler-time metadata for closed signed-i64 literal groups. */
public final class ScalarSwitchMask {
    private ScalarSwitchMask() { }

    public record Plan(long lo, long hi, long low, long high) {
        public boolean matches(long value) {
            if (value < lo || value > hi) return false;
            long word = (value & 64L) == 0 ? low : high;
            return ((word >>> (int) (value & 63L)) & 1L) != 0;
        }
    }

    /** Null means the ordinary comparison path is required. */
    public static Plan compile(long[] labels) {
        if (labels.length < 8 || labels.length > 64) return null;
        long lo = Long.MAX_VALUE, hi = Long.MIN_VALUE;
        long low = 0, high = 0;
        for (long label : labels) {
            lo = Math.min(lo, label);
            hi = Math.max(hi, label);
            long bit = 1L << (int) (label & 63L);
            if ((label & 64L) == 0) low |= bit;
            else high |= bit;
        }
        if (Long.compareUnsigned(hi - lo, 128L) >= 0) return null;
        return new Plan(lo, hi, low, high);
    }
}
