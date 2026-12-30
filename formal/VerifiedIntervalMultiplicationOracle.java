package dev.oreslang.types;

import java.util.ArrayList;
import java.util.List;
import dev.oreslang.types.RefinementProofs.Interval;

/** Standalone differential test of the actual interval primitive, not a guest compiler proof. */
public final class VerifiedIntervalMultiplicationOracle {
    private static void check(Interval a, Interval b, long lo, long hi) {
        Interval result = a.times(b);
        if (result.minimum() != lo || result.maximum() != hi)
            throw new AssertionError(a + " * " + b + " -> " + result + " expected " + lo + ":" + hi);
    }
    private static void reject(Interval a, Interval b) {
        try { a.times(b); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("overflow accepted: " + a + " * " + b);
    }
    public static void main(String[] args) {
        List<Interval> intervals = new ArrayList<>();
        for (long a=-8; a<=8; a++) for (long b=a; b<=8; b++) intervals.add(new Interval(a,b));
        long pairs=0, products=0;
        for (Interval a : intervals) for (Interval b : intervals) {
            long lo=Long.MAX_VALUE, hi=Long.MIN_VALUE;
            for (long x=a.minimum(); x<=a.maximum(); x++)
                for (long y=b.minimum(); y<=b.maximum(); y++) {
                    long p=Math.multiplyExact(x,y);
                    lo=Math.min(lo,p); hi=Math.max(hi,p); products++;
                }
            check(a,b,lo,hi); pairs++;
        }
        long[] values={Long.MIN_VALUE,Long.MIN_VALUE+1,-3037000500L,-3037000499L,-2,-1,0,1,2,3037000499L,3037000500L,Long.MAX_VALUE-1,Long.MAX_VALUE};
        int safe=0, overflow=0;
        for(long x:values) for(long y:values) {
            long p;
            try { p=Math.multiplyExact(x,y); }
            catch(ArithmeticException expected) { reject(Interval.exactly(x),Interval.exactly(y)); overflow++; continue; }
            check(Interval.exactly(x),Interval.exactly(y),p,p); safe++;
        }
        check(Interval.anyI64(),Interval.exactly(0),0,0);
        check(Interval.anyI64(),Interval.exactly(1),Long.MIN_VALUE,Long.MAX_VALUE);
        reject(Interval.anyI64(),Interval.exactly(-1));
        reject(new Interval(-3037000500L,3037000500L),new Interval(-3037000500L,3037000500L));
        if(pairs!=23409 || products!=938961 || safe+overflow!=169 || safe==0 || overflow==0)
            throw new AssertionError("unexpected coverage "+pairs+" "+products+" "+safe+" "+overflow);
        System.out.println("INTERVAL_MULTIPLICATION_ORACLE_PASS pairs="+pairs+" products="+products+" safe="+safe+" overflow="+overflow);
    }
}
