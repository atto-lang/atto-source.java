package dev.oreslang.compiler;

import java.math.BigInteger;
import java.util.Random;
import static dev.oreslang.compiler.HeterogeneousPlacementPolicy.*;

/** Standalone host differential; no GPU provider or guest execution. */
public final class HeterogeneousPlacementPolicyReferenceMain {
    private static long cases;
    private static Choice oracle(Hint hint, boolean cpu, boolean eligible, boolean available,
                                 long work, long size, long budget, long cross, long roots) {
        boolean gpu = eligible && available && work != 0 && size != -1 && size <= budget;
        boolean worthwhile = BigInteger.valueOf(work).compareTo(BigInteger.valueOf(cross)
                .multiply(BigInteger.valueOf(roots).add(BigInteger.ONE))) >= 0;
        return switch (hint) {
            case CPU -> cpu ? Choice.CPU : Choice.REJECT;
            case GPU -> gpu ? Choice.GPU_CANDIDATE : Choice.REJECT;
            case AUTO -> gpu && (!cpu || worthwhile) ? Choice.GPU_CANDIDATE
                    : cpu ? Choice.CPU : Choice.REJECT;
        };
    }
    private static void check(Hint hint, boolean cpu, boolean eligible, boolean available,
                              long work, long size, long budget, long cross, long roots) {
        var actual = choose(hint, cpu, eligible, available, work, size, budget, cross, roots);
        var expected = oracle(hint, cpu, eligible, available, work, size, budget, cross, roots);
        if (actual != expected) throw new AssertionError("placement mismatch: " + actual + " != " + expected);
        cases++;
    }
    public static void main(String[] args) {
        long[] bounds = {0, 1, 2, 3, 127, 128, Long.MAX_VALUE / 2, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        long[] sizes = {-1, 0, 1, Long.MAX_VALUE};
        for (var hint : Hint.values()) for (int flags=0; flags<8; flags++)
            for (long work : bounds) for (long size : sizes) for (long budget : bounds)
                for (long cross : bounds) for (long roots : bounds)
                    check(hint, (flags&1)!=0, (flags&2)!=0, (flags&4)!=0, work, size, budget, cross, roots);
        var rng = new Random(521);
        for (int i=0; i<100_000; i++) check(Hint.values()[i%3], rng.nextBoolean(), rng.nextBoolean(),
                rng.nextBoolean(), rng.nextLong() & Long.MAX_VALUE, rng.nextLong() & Long.MAX_VALUE,
                rng.nextLong() & Long.MAX_VALUE, rng.nextLong() & Long.MAX_VALUE, rng.nextLong() & Long.MAX_VALUE);
        if (choose(Hint.AUTO, true, true, true, Long.MAX_VALUE, 1, 1, Long.MAX_VALUE, 1) != Choice.CPU)
            throw new AssertionError("saturation must not create false crossover eligibility");
        if (choose(Hint.GPU, true, true, true, 1, -1, 1, 0, 0) != Choice.REJECT)
            throw new AssertionError("unknown working set cannot authorize candidate");
        for (int i=0; i<5; i++) {
            long[] v = {1, 1, 1, 1, 1}; v[i] = -2;
            try { choose(Hint.AUTO, true, true, true, v[0], v[1], v[2], v[3], v[4]); }
            catch (IllegalArgumentException expected) { continue; }
            throw new AssertionError("negative input admitted: " + i);
        }
        System.out.println("PLACEMENT_REFERENCE_PASS cases=" + cases + " controls=7");
    }
}
