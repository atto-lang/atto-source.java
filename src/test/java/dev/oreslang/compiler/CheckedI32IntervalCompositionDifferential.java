package dev.oreslang.compiler;

import java.util.Optional;

/** Checks actual interval helper composition against concrete conjunctions. */
public final class CheckedI32IntervalCompositionDifferential {
    private static final String[] OPS = {"<", "<=", ">", ">=", "eq", "neq"};
    private static boolean test(long x, long k, String op) {
        return switch (op) {
            case "<" -> x < k;
            case "<=" -> x <= k;
            case ">" -> x > k;
            case ">=" -> x >= k;
            case "eq" -> x == k;
            case "neq" -> x != k;
            default -> throw new AssertionError(op);
        };
    }
    private static boolean contains(Optional<CheckedI32IntervalMeet.Bounds> b, long x) {
        return b.isPresent() && b.get().lo() <= x && x <= b.get().hi();
    }
    public static void main(String[] args) {
        long configs = 0, points = 0, selected = 0, bottom = 0, conservative = 0;
        for (int lo = -4; lo <= 4; lo++) for (int hi = lo; hi <= 4; hi++)
            for (int k = -5; k <= 5; k++) for (int j = -5; j <= 5; j++)
                for (String p : OPS) for (String q : OPS) {
                    var input = new CheckedI32IntervalMeet.Bounds(lo, hi);
                    final int threshold = j;
                    var result = CheckedI32IntervalMeet.restrict(input, k, p)
                            .flatMap(b -> CheckedI32IntervalMeet.restrict(b, threshold, q));
                    long concrete = 0;
                    for (long x = lo; x <= hi; x++) {
                        points++;
                        if (test(x, k, p) && test(x, j, q)) {
                            concrete++; selected++;
                            if (!contains(result, x)) throw new AssertionError("lost reachable value");
                        } else if (contains(result, x)) conservative++;
                    }
                    if (result.isEmpty()) {
                        if (concrete != 0) throw new AssertionError("unsound bottom");
                        bottom++;
                    }
                    if (result.isPresent() && (result.get().lo() < lo || result.get().hi() > hi))
                        throw new AssertionError("interval widened outside input");
                    configs++;
                }
        if (configs != 196020 || points != 718740) throw new AssertionError("incomplete census " + configs + "/" + points);
        System.out.println("JAVA_I32_INTERVAL_COMPOSITION_PASS configurations=" + configs + " points=" + points
                + " selected=" + selected + " bottom=" + bottom + " conservative=" + conservative);
    }
}
