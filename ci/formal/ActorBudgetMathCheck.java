package dev.oreslang.runtime;

import java.math.BigInteger;
import java.util.Random;

/** Dependency-free executable check of the production admission predicate. */
public final class ActorBudgetMathCheck {
    private static boolean oracle(long a, long b, long request, long limit) {
        return a >= 0 && b >= 0 && request >= 0 && limit >= 0
                && BigInteger.valueOf(a).add(BigInteger.valueOf(b))
                        .add(BigInteger.valueOf(request)).compareTo(BigInteger.valueOf(limit)) <= 0;
    }

    private static void check(long a, long b, long request, long limit) {
        boolean expected = oracle(a, b, request, limit);
        if (ActorBudgetMath.canReserve(a, b, request, limit) != expected
                || ActorBudgetMath.canReserve(b, a, request, limit) != expected) {
            throw new AssertionError("admission mismatch");
        }
    }

    public static void main(String[] args) {
        long[] boundary = {Long.MIN_VALUE, -1, 0, 1, 2, Long.MAX_VALUE - 2,
                Long.MAX_VALUE - 1, Long.MAX_VALUE};
        long cases = 0;
        for (long a : boundary) for (long b : boundary)
            for (long r : boundary) for (long l : boundary) {
                check(a, b, r, l); cases++;
            }
        var random = new Random(0x4154544fL);
        for (int i = 0; i < 100_000; i++) {
            check(random.nextLong() & Long.MAX_VALUE, random.nextLong() & Long.MAX_VALUE,
                    random.nextLong() & Long.MAX_VALUE, random.nextLong() & Long.MAX_VALUE);
            cases++;
        }
        System.out.printf("cases=%d predicateComparisons=%d%n", cases, 2 * cases);
    }
}
