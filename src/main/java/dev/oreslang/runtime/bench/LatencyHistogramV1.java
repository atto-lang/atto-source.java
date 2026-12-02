package dev.oreslang.runtime.bench;

import java.util.Arrays;

/**
 * Fixed-memory log-linear latency histogram (HDR-style) for nanosecond values.
 *
 * <p>Each power-of-two range is split into 2^{@code precisionBits} linear
 * sub-buckets, so the relative error of any reported percentile is at most
 * 2^-precisionBits (0.78% at the default of 7 bits). Recording never
 * allocates and never blocks. One owner records; snapshots are merged
 * explicitly, so it is safe as actor-local state.
 */
public final class LatencyHistogramV1 {
    private final int precisionBits;
    private final int subBuckets;
    private final long[] counts;
    private long total;
    private long min = Long.MAX_VALUE;
    private long max;
    private double sum;

    public LatencyHistogramV1() {
        this(7);
    }

    public LatencyHistogramV1(int precisionBits) {
        if (precisionBits < 1 || precisionBits > 10) throw new IllegalArgumentException("precisionBits must be in [1, 10]");
        this.precisionBits = precisionBits;
        this.subBuckets = 1 << precisionBits;
        this.counts = new long[(64 - precisionBits) * subBuckets];
    }

    // Range 0 holds exact values [0, 2^p). Range k >= 1 holds values whose
    // highest set bit is p + k - 1, split into 2^p linear sub-buckets of
    // width 2^(k-1), so width / value <= 2^-p.
    private int index(long v) {
        if (v < subBuckets) return (int) v;
        int exp = 63 - Long.numberOfLeadingZeros(v) - precisionBits; // >= 0
        int sub = (int) (v >>> exp) - subBuckets; // [0, subBuckets)
        return (exp + 1) * subBuckets + sub;
    }

    private long lowerBound(int idx) {
        int range = idx / subBuckets;
        int sub = idx % subBuckets;
        if (range == 0) return sub;
        return ((long) (sub + subBuckets)) << (range - 1);
    }

    private long upperBound(int idx) {
        int range = idx / subBuckets;
        if (range == 0) return lowerBound(idx);
        return lowerBound(idx) + (1L << (range - 1)) - 1;
    }

    public void record(long nanos) {
        if (nanos < 0) throw new IllegalArgumentException("latency must be non-negative");
        int idx = index(nanos);
        long nextTotal = Math.addExact(total, 1);
        counts[idx]++;
        total = nextTotal;
        sum += nanos;
        if (nanos < min) min = nanos;
        if (nanos > max) max = nanos;
    }

    public long count() { return total; }
    public long min() { return total == 0 ? 0 : min; }
    public long max() { return max; }
    public double mean() { return total == 0 ? 0 : (double) sum / total; }

    /** Value at quantile q in [0, 1], reported as the bucket's upper bound clamped to the true max. */
    public long percentile(double q) {
        if (!(q >= 0 && q <= 1)) throw new IllegalArgumentException("quantile must be in [0, 1]");
        if (total == 0) return 0;
        long rank = Math.max(1, (long) Math.ceil(q * total));
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            seen += counts[i];
            if (seen >= rank) return Math.min(upperBound(i), max);
        }
        return max;
    }

    public void merge(LatencyHistogramV1 other) {
        if (other.precisionBits != precisionBits) throw new IllegalArgumentException("precision mismatch");
        long nextTotal = Math.addExact(total, other.total);
        for (int i = 0; i < counts.length; i++) counts[i] += other.counts[i];
        total = nextTotal;
        sum += other.sum;
        if (other.total > 0) {
            min = Math.min(min, other.min);
            max = Math.max(max, other.max);
        }
    }

    public void reset() {
        Arrays.fill(counts, 0);
        total = 0;
        sum = 0;
        min = Long.MAX_VALUE;
        max = 0;
    }

    public String summary() {
        return String.format("n=%d p50=%d p90=%d p99=%d p999=%d max=%d mean=%.1f",
                total, percentile(.5), percentile(.9), percentile(.99), percentile(.999), max, mean());
    }
}
