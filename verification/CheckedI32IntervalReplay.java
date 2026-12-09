package dev.oreslang.compiler;

public final class CheckedI32IntervalReplay {
    private static final String[] OPS = {"<", "<=", ">", ">=", "eq", "neq", "==", "!="};
    private static boolean test(String op, long x, long k) {
        return switch (op) {
            case "<" -> x < k; case "<=" -> x <= k;
            case ">" -> x > k; case ">=" -> x >= k;
            case "eq", "==" -> x == k; case "neq", "!=" -> x != k;
            default -> throw new AssertionError(op);
        };
    }
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        long cases = 0, joins = 0, boundaries = 0;
        var bottom = CheckedI32Interval.bottom();
        for (int l = -16; l <= 16; l++) for (int h = l; h <= 16; h++) {
            var input = CheckedI32Interval.of(l, h);
            require(bottom.join(input).equals(input) && input.join(bottom).equals(input));
            for (int k = -17; k <= 17; k++) for (String op : OPS) for (boolean truth : new boolean[]{false,true}) {
                var actual = input.refine(op, k, truth);
                long low = Long.MAX_VALUE, high = Long.MIN_VALUE;
                for (int x = l; x <= h; x++) if (test(op, x, k) == truth) {
                    low = Math.min(low, x); high = Math.max(high, x);
                }
                require(actual.equals(CheckedI32Interval.of(low, high)));
                require(bottom.refine(op,k,truth).equals(bottom));
                cases++;
            }
            for (int k = -16; k <= 16; k++) for (int m = k; m <= 16; m++) {
                var other = CheckedI32Interval.of(k,m);
                require(input.join(other).equals(CheckedI32Interval.of(Math.min(l,k),Math.max(h,m))));
                joins++;
            }
        }
        long min = Integer.MIN_VALUE, max = Integer.MAX_VALUE;
        long[] points = {min,min+1,-1,0,1,max-1,max};
        for (long k : points) for (String op : OPS) for (boolean truth : new boolean[]{false,true}) {
            var actual = CheckedI32Interval.of(min,max).refine(op,k,truth);
            for (long x : points) if (test(op,x,k)==truth)
                require(actual.reachable() && actual.lo()<=x && x<=actual.hi());
            boundaries++;
        }
        require(!CheckedI32Interval.of(min,max).refine("<",min,true).reachable());
        require(!CheckedI32Interval.of(min,max).refine(">",max,true).reachable());
        require(!CheckedI32Interval.of(min,max).refine("<",0,true).refine(">=",0,true).reachable());
        System.out.printf("CHECKED_I32_INTERVAL_PASS transfers=%d joins=%d boundary_transfers=%d%n", cases,joins,boundaries);
    }
}
