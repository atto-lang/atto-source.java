package dev.oreslang;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Candidate inventory only; the separate JUnit guest test executes the compiler. */
final class TypedMulTrapPlan {
    private static final long[] EDGES = {Long.MIN_VALUE, Long.MIN_VALUE + 1,
            -3037000500L, -3037000499L, -2, -1, 0, 1, 2,
            3037000499L, 3037000500L, Long.MAX_VALUE - 1, Long.MAX_VALUE};
    record Candidate(long a, long b, String spelling, Long product, String source) { }

    static List<Candidate> cases() {
        var rows = new ArrayList<Candidate>();
        for (String spelling : List.of("trap", "trap!")) {
            for (long a : EDGES) for (long b : EDGES) {
                Long value;
                try { value = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).longValueExact(); }
                catch (ArithmeticException e) { value = null; }
                String ok = value == null ? "return 1;" :
                        "if value eq " + value + " then return 42; fi return 2;";
                String err = value != null ? "return 3;" :
                        "if error is type ArithmeticOverflowError then return 42; fi return 4;";
                String source = """
                        // oreslang:checked-i64-v1
                        fnc checked(int a, int b): int { return a * b; }
                        pub fnc main(): int {
                          val outcome = %s checked(%d, %d);
                          do match outcome over
                            on Ok(value) -> { %s }
                            on Err(error) -> { %s }
                          end
                          return 5;
                        }
                        """.formatted(spelling, a, b, ok, err);
                rows.add(new Candidate(a, b, spelling, value, source));
            }
        }
        return List.copyOf(rows);
    }

    public static void main(String[] args) {
        var rows = cases();
        long values = rows.stream().filter(x -> x.product() != null).count();
        var sources = new HashSet<String>();
        for (var row : rows) {
            if (!sources.add(row.source())) throw new AssertionError("duplicate source");
            Long exact;
            try { exact = Math.multiplyExact(row.a(), row.b()); }
            catch (ArithmeticException e) { exact = null; }
            if (!java.util.Objects.equals(exact, row.product())) throw new AssertionError("oracle mismatch");
        }
        if (rows.size() != 338 || values != 198) throw new AssertionError("matrix drift");
        System.out.println("PLAN_ONLY cases=338 values=198 overflows=140 compiler=NOT_EXECUTED");
    }
}
