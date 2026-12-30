package dev.oreslang.compiler;

import static dev.oreslang.compiler.CheckedI32IntervalDomain.*;

/** Standalone replay; independent concrete membership oracle. */
public final class CheckedI32IntervalDomainReplay {
    static boolean holds(Compare op, int x, int k) {
        return switch(op) { case LT -> x < k; case LE -> x <= k; case GT -> x > k; case GE -> x >= k; case EQ -> x == k; case NE -> x != k; };
    }
    static void require(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        int[] v = {Integer.MIN_VALUE,Integer.MIN_VALUE+1,-16,-8,-2,-1,0,1,2,8,16,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        var domains = new java.util.ArrayList<CheckedI32IntervalDomain>();
        domains.add(EMPTY);
        for (int a : v) for (int b : v) if (a<=b) domains.add(new CheckedI32IntervalDomain(a,b));
        long refine=0, joins=0, compose=0, exactHulls=0;
        for (var d : domains) {
            require(d.hull(EMPTY).equals(d) && EMPTY.hull(d).equals(d));
            for (var e : domains) for (int x : v) {
                require(d.intersect(e).contains(x)==(d.contains(x)&&e.contains(x)));
                require(!(d.contains(x)||e.contains(x))||d.hull(e).contains(x));
                joins++;
            }
            for (Compare op : Compare.values()) for (int k:v) for (boolean truth:new boolean[]{false,true}) {
                var r=d.refine(op,k,truth);
                // Independent endpoint oracle: comparison changes only at k.
                long first=Long.MAX_VALUE, last=Long.MIN_VALUE;
                for(long x:new long[]{d.lo(),d.hi(),(long)k-1,k,(long)k+1}) {
                    if(d.contains(x) && holds(op,Math.toIntExact(x),k)==truth) {
                        first=Math.min(first,x); last=Math.max(last,x);
                    }
                }
                require(first>last ? r.empty() : r.lo()==first && r.hi()==last);
                exactHulls++;
                for(int x:v) {
                    require(!r.contains(x)||d.contains(x));
                    require(!(d.contains(x)&&holds(op,x,k)==truth)||r.contains(x));
                    if(op!=Compare.NE && op!=Compare.EQ || truth==(op==Compare.EQ))
                        require(r.contains(x)==(d.contains(x)&&holds(op,x,k)==truth));
                    refine++;
                }
                for(int x:v) for(boolean and:new boolean[]{false,true}) {
                    // Independent second predicate x >= 0, both truth values.
                    var s=and==truth?r.refine(Compare.GE,0,truth):r.hull(d.refine(Compare.GE,0,truth));
                    boolean p=and?(holds(op,x,k)&&x>=0):(holds(op,x,k)||x>=0);
                    require(!(d.contains(x)&&p==truth)||s.contains(x));
                    compose++;
                }
            }
        }
        require(FULL.refine(Compare.LT,Integer.MIN_VALUE,true).empty());
        require(FULL.refine(Compare.GT,Integer.MAX_VALUE,true).empty());
        require(FULL.refine(Compare.LT,0,true).refine(Compare.GE,0,true).empty());
        require(new CheckedI32IntervalDomain(0,0).refine(Compare.NE,0,true).empty());
        System.out.printf("I32_INTERVAL_DOMAIN_PASS refinements=%d joins=%d compositions=%d exact_hulls=%d%n",refine,joins,compose,exactHulls);
    }
}
