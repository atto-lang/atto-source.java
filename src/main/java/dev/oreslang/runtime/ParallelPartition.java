package dev.oreslang.runtime;

/** Checked row partition geometry, not a scheduler or an ownership permit. */
public final class ParallelPartition {
    private ParallelPartition() {}
    public record Range(long begin, long end) {}

    // Java's supported domain is nonnegative signed long rows and positive
    // signed int worker counts. The remainder product is below 2^62.
    public static Range split(long rows, int workers, int worker) {
        if (rows < 0 || workers <= 0 || worker < 0 || worker >= workers) {
            throw new IllegalArgumentException("invalid parallel partition dimensions");
        }
        long q = rows / workers, r = rows % workers;
        return new Range(boundary(q, r, workers, worker), boundary(q, r, workers, (long) worker + 1));
    }

    private static long boundary(long q, long r, int workers, long index) {
        return Math.addExact(Math.multiplyExact(q, index), Math.multiplyExact(r, index) / workers);
    }
}
