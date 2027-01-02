package dev.oreslang.compiler;

import java.util.Optional;

public final class CheckedI32PredicateFlowReplay {
    private static final String[] OPS = {"<", "<=", ">", ">=", "eq", "neq"};
    private static final boolean[] BOOL = {false,true};
    private static boolean test(String op, long x, long k) {
        return switch (op) {
            case "<" -> x < k; case "<=" -> x <= k;
            case ">" -> x > k; case ">=" -> x >= k;
            case "eq" -> x == k; case "neq" -> x != k;
            default -> throw new AssertionError(op);
        };
    }
    private static Optional<CheckedI32Interval> live(CheckedI32Interval v) {
        return v.reachable() ? Optional.of(v) : Optional.empty();
    }
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        long cases=0, witnesses=0, empty=0;
        for(int lo=-4;lo<=4;lo++) for(int hi=lo;hi<=4;hi++)
            for(int a=-5;a<=5;a++) for(int b=-5;b<=5;b++)
                for(String p:OPS) for(String q:OPS) for(boolean and:BOOL) for(boolean truth:BOOL) {
                    final int k=a, m=b;
                    var result=CheckedI32PredicateFlow.compose(CheckedI32Interval.of(lo,hi),and,truth,
                        v->live(v.refine(p,k,truth)),v->live(v.refine(q,m,truth)),CheckedI32Interval::join);
                    if(result.isEmpty()) empty++;
                    else require(result.get().lo()>=lo && result.get().hi()<=hi);
                    for(int x=lo;x<=hi;x++) {
                        boolean left=test(p,x,k), right=test(q,x,m);
                        if((and ? left && right : left || right)==truth) {
                            require(result.isPresent() && result.get().lo()<=x && x<=result.get().hi());
                            witnesses++;
                        }
                    }
                    cases++;
                }
        var bottom=Optional.<CheckedI32Interval>empty();
        var full=CheckedI32Interval.of(Integer.MIN_VALUE,Integer.MAX_VALUE);
        require(CheckedI32PredicateFlow.compose(full,true,true,v->bottom,
            v->{throw new AssertionError("right reached after bottom");},CheckedI32Interval::join).isEmpty());
        require(CheckedI32PredicateFlow.compose(full,false,false,v->bottom,
            v->{throw new AssertionError("right reached after bottom");},CheckedI32Interval::join).isEmpty());
        require(CheckedI32PredicateFlow.compose(full,false,true,v->bottom,Optional::of,CheckedI32Interval::join).orElseThrow().equals(full));
        require(CheckedI32PredicateFlow.compose(full,true,false,Optional::of,v->bottom,CheckedI32Interval::join).orElseThrow().equals(full));
        System.out.printf("CHECKED_I32_PREDICATE_FLOW_PASS cases=%d witnesses=%d bottom=%d%n",cases,witnesses,empty);
    }
}
