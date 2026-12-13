package dev.oreslang.compiler;

import java.util.Optional;

/** Standalone differential test of the actual production interval helper. */
public final class CheckedI32IntervalMeetDifferential {
    private static final String[] OPS = {"<", "<=", ">", ">=", "eq", "neq", "==", "!="};

    private static boolean accepts(long x, long k, String op) {
        return switch (op) {
            case "<" -> x < k;
            case "<=" -> x <= k;
            case ">" -> x > k;
            case ">=" -> x >= k;
            case "eq", "==" -> x == k;
            case "neq", "!=" -> x != k;
            default -> throw new AssertionError(op);
        };
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        long configurations = 0, points = 0, empty = 0, boundary = 0;
        for (int lo = -8; lo <= 8; lo++) for (int hi = lo; hi <= 8; hi++)
            for (int k = -9; k <= 9; k++) for (String op : OPS) {
                var result = CheckedI32IntervalMeet.restrict(new CheckedI32IntervalMeet.Bounds(lo, hi), k, op);
                long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
                for (long x = lo; x <= hi; x++) {
                    points++;
                    if (accepts(x, k, op)) { min = Math.min(min, x); max = Math.max(max, x); }
                }
                Optional<CheckedI32IntervalMeet.Bounds> expected = min > max ? Optional.empty()
                        : Optional.of(new CheckedI32IntervalMeet.Bounds(min, max));
                require(result.equals(expected), "small-domain hull mismatch " + lo + ":" + hi + " " + op + " " + k);
                if (result.isEmpty()) empty++;
                configurations++;
            }
        long[] edges = {Integer.MIN_VALUE, (long) Integer.MIN_VALUE + 1, -46341, -1, 0, 1, 46341,
                (long) Integer.MAX_VALUE - 1, Integer.MAX_VALUE};
        for (long lo : edges) for (long hi : edges) if (lo <= hi)
            for (long k : edges) for (String op : OPS) {
                var result = CheckedI32IntervalMeet.restrict(new CheckedI32IntervalMeet.Bounds(lo, hi), k, op);
                // Every predicate changes truth only at k. The interval extrema and
                // adjacent threshold points therefore suffice to find its exact hull.
                long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
                for (long x : new long[]{lo, hi, k - 1, k, k + 1}) {
                    if (x >= lo && x <= hi && accepts(x, k, op)) {
                        min = Math.min(min, x); max = Math.max(max, x);
                    }
                }
                Optional<CheckedI32IntervalMeet.Bounds> expected = min > max ? Optional.empty()
                        : Optional.of(new CheckedI32IntervalMeet.Bounds(min, max));
                require(result.equals(expected), "endpoint hull mismatch " + lo + ":" + hi + " " + op + " " + k);
                boundary++;
            }
        require(configurations == 23256 && points == 147288 && boundary == 3240,
                "incomplete differential census " + configurations + "/" + points + "/" + boundary);
        System.out.println("JAVA_I32_INTERVAL_MEET_PASS configurations=" + configurations + " points=" + points
                + " empty=" + empty + " boundary=" + boundary);
    }
}
