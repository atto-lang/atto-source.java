package dev.oreslang.runtime;

import java.math.BigInteger;
import java.util.SplittableRandom;

/** Standalone focused host test; no compiler or scheduler dependency. */
public final class LogicalCpuBudgetProbe {
    private static void expect(boolean actual, boolean expected) {
        if (actual != expected) throw new AssertionError("CPU debt mismatch");
    }

    public static void main(String[] args) {
        long[] edges = {0, 1, 2, 999_999, 1_000_000, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        long checks = 0;
        for (long limit : edges) {
            if (limit == 0) continue;
            for (long initial : edges) for (long delta : edges) {
                LogicalCpuBudget debt = new LogicalCpuBudget(limit, initial);
                boolean expected = BigInteger.valueOf(initial).add(BigInteger.valueOf(delta))
                        .compareTo(BigInteger.valueOf(limit)) > 0;
                expect(debt.exceedsWithPending(delta), expected);
                debt.charge(delta);
                expect(debt.exceedsWithPending(0), expected);
                checks += 2;
            }
        }
        SplittableRandom rng = new SplittableRandom(12062026);
        for (int i = 0; i < 10_000; i++) {
            long limit = (rng.nextLong() & Long.MAX_VALUE) | 1L;
            long initial = rng.nextLong() & Long.MAX_VALUE;
            LogicalCpuBudget debt = new LogicalCpuBudget(limit, initial);
            BigInteger sum = BigInteger.valueOf(initial);
            BigInteger bound = BigInteger.valueOf(limit);
            for (int j = 0; j < 12; j++) {
                long delta = j % 3 == 0 ? 0 : rng.nextLong() & Long.MAX_VALUE;
                BigInteger next = sum.add(BigInteger.valueOf(delta));
                expect(debt.exceedsWithPending(delta), next.compareTo(bound) > 0);
                expect(debt.exceedsWithPending(0), sum.compareTo(bound) > 0);
                debt.charge(delta);
                sum = next;
                expect(debt.exceedsWithPending(0), sum.compareTo(bound) > 0);
                checks += 3;
            }
        }
        LogicalCpuBudget exact = new LogicalCpuBudget(Long.MAX_VALUE, Long.MAX_VALUE);
        expect(exact.exceedsWithPending(0), false);
        exact.charge(1);
        expect(exact.exceedsWithPending(0), true);
        try { exact.charge(-1); throw new AssertionError("negative charge accepted"); }
        catch (IllegalArgumentException expected) { /* rejected */ }
        expect(exact.exceedsWithPending(0), true);
        System.out.println("PASS: " + checks + " oracle comparisons plus boundary and invalid-input checks");
    }
}
