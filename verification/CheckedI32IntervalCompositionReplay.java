package dev.oreslang.compiler;

/** Exercises the compiler-connected interval helper, without changing admission. */
public final class CheckedI32IntervalCompositionReplay {
    private static boolean holds(String op, long x, long k) {
        return switch (op) {
            case "<" -> x < k; case "<=" -> x <= k;
            case ">" -> x > k; case ">=" -> x >= k;
            case "eq", "==" -> x == k; case "neq", "!=" -> x != k;
            default -> throw new AssertionError(op);
        };
    }
    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("interval composition mismatch");
    }
    public static void main(String[] args) {
        long min = Integer.MIN_VALUE, max = Integer.MAX_VALUE;
        long[] v = {min,min+1,-16,-8,-2,-1,0,1,2,8,16,max-1,max};
        String[] ops = {"<","<=",">",">=","eq","neq","==","!="};
        var states = new java.util.ArrayList<CheckedI32Interval>();
        states.add(CheckedI32Interval.bottom());
        for (long l : v) for (long h : v) if (l <= h) states.add(CheckedI32Interval.of(l,h));
        long refinements=0, joins=0, compositions=0, hulls=0;
        for (var a : states) {
            for (var b : states) for (long x : v) {
                require(a.intersect(b).contains(x) == (a.contains(x) && b.contains(x)));
                require(!(a.contains(x) || b.contains(x)) || a.join(b).contains(x));
                joins++;
            }
            for (String op : ops) for (long k : v) for (boolean truth : new boolean[]{false,true}) {
                var r = a.refine(op,k,truth);
                long lo=Long.MAX_VALUE, hi=Long.MIN_VALUE;
                for (long x : new long[]{a.lo(),a.hi(),k-1,k,k+1}) {
                    if (a.contains(x) && holds(op,x,k)==truth) {
                        lo=Math.min(lo,x); hi=Math.max(hi,x);
                    }
                }
                require(r.equals(CheckedI32Interval.of(lo,hi))); hulls++;
                for (long x : v) {
                    require(!r.contains(x) || a.contains(x));
                    require(!(a.contains(x) && holds(op,x,k)==truth) || r.contains(x));
                    refinements++;
                    for (boolean and : new boolean[]{false,true}) {
                        var q = and==truth ? r.refine(">=",0,truth) : r.join(a.refine(">=",0,truth));
                        boolean p = and ? holds(op,x,k)&&x>=0 : holds(op,x,k)||x>=0;
                        require(!(a.contains(x) && p==truth) || q.contains(x)); compositions++;
                    }
                }
            }
        }
        require(!CheckedI32Interval.of(min,max).refine("<",0,true).refine(">=",0,true).reachable());
        require(!CheckedI32Interval.of(min,max).refine("<",min,true).reachable());
        require(!CheckedI32Interval.of(min,max).refine(">",max,true).reachable());
        require(!CheckedI32Interval.of(0,0).refine("neq",0,true).reachable());
        System.out.printf("I32_COMPOSITION_PASS refinements=%d joins=%d compositions=%d exact_hulls=%d%n",refinements,joins,compositions,hulls);
    }
}
