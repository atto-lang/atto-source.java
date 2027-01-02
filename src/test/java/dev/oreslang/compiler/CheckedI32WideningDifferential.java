package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Optional;
import dev.oreslang.compiler.CheckedI32IntervalMeet.Bounds;

public final class CheckedI32WideningDifferential {
    private static boolean sub(Optional<Bounds> a, Optional<Bounds> b) {
        return a.isEmpty() || b.isPresent() && b.get().lo() <= a.get().lo()
                && a.get().hi() <= b.get().hi();
    }
    private static int rank(Optional<Bounds> r) {
        if (r.isEmpty()) return 0;
        return 1 + (r.get().lo() == Integer.MIN_VALUE ? 1 : 0)
                + (r.get().hi() == Integer.MAX_VALUE ? 1 : 0);
    }
    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("widening differential mismatch");
    }
    public static void main(String[] args) {
        long pairs = 0, triples = 0, strict = 0;
        long[][] domains = {{-4,-3,-2,-1,0,1,2,3,4},
                {Integer.MIN_VALUE,(long)Integer.MIN_VALUE+1,-46341,-1,0,1,46341,
                 (long)Integer.MAX_VALUE-1,Integer.MAX_VALUE}};
        for (long[] v : domains) {
            var states = new ArrayList<Optional<Bounds>>();
            states.add(Optional.empty());
            for (int i = 0; i < v.length; i++) for (int j = i; j < v.length; j++)
                states.add(Optional.of(new Bounds(v[i],v[j])));
            for (var a : states) for (var b : states) {
                var w = CheckedI32IntervalMeet.widen(a,b);
                require(sub(a,w) && sub(b,w));
                require(w.equals(a) == sub(b,a));
                require(rank(w) >= rank(a) && rank(w) <= 3);
                if (!w.equals(a)) { require(rank(w) > rank(a)); strict++; }
                require(CheckedI32IntervalMeet.widen(w,b).equals(w));
                pairs++;
                for (var c : states) {
                    var next = CheckedI32IntervalMeet.widen(w,c);
                    require(sub(w,next) && sub(c,next));
                    if (!next.equals(w)) require(rank(next) > rank(w));
                    require(rank(next) <= 3);
                    triples++;
                }
            }
        }
        require(pairs == 4232 && triples == 194672);
        var b = Optional.of(new Bounds(0,0));
        var lower = CheckedI32IntervalMeet.widen(b,Optional.of(new Bounds(-1,0)));
        require(lower.equals(Optional.of(new Bounds(Integer.MIN_VALUE,0))));
        require(CheckedI32IntervalMeet.widen(lower,Optional.of(new Bounds(0,1)))
                .equals(Optional.of(new Bounds(Integer.MIN_VALUE,Integer.MAX_VALUE))));
        System.out.println("JAVA_I32_WIDENING_PASS pairs=" + pairs + " triples=" + triples + " strict=" + strict);
    }
}
