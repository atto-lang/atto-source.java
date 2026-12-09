package dev.oreslang.runtime;
import java.util.Arrays;
import java.util.function.LongConsumer;
public final class OwnerCompletionBenchmarkTest {
    private static final class Probe implements LongConsumer {
        long seen;
        public void accept(long v){seen=v;}
    }
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static void cycle(OwnerCompletionPump p,OwnerCompletionPump.ReservationScratch s,Probe cb,long v)throws Exception{
        check(p.reserveInto(s));
        check(p.completeScalar(s.pumpIdentity,s.slot,s.generation,v));
        check(p.runOne(0,cb)==OwnerCompletionPump.Result.RAN&&cb.seen==v);
    }
    private static void bench(int cap)throws Exception{
        var p=new OwnerCompletionPump(cap);var s=new OwnerCompletionPump.ReservationScratch();var cb=new Probe();
        final int rounds=200000,samples=20000;
        for(int i=0;i<32768;i++)cycle(p,s,cb,i);
        long start=System.nanoTime();
        for(int i=0;i<rounds;i++)cycle(p,s,cb,i);
        long elapsed=System.nanoTime()-start;
        long[] times=new long[samples];
        for(int i=0;i<samples;i++){long t=System.nanoTime();cycle(p,s,cb,i);times[i]=System.nanoTime()-t;}
        Arrays.sort(times);check(elapsed>0&&times[0]>=0);
        p.seal();check(p.runOne(0,cb)==OwnerCompletionPump.Result.DRAINED);
        System.out.printf(java.util.Locale.ROOT,"JAVA_OWNER_BENCH capacity=%d rounds=%d elapsed_ns=%d samples=%d p50_ns=%d p95_ns=%d p99_ns=%d max_ns=%d%n",cap,rounds,elapsed,samples,times[9999],times[18999],times[19799],times[19999]);
    }
    public static void main(String[] args)throws Exception{
        for(int c:new int[]{1,8,64})bench(c);
        System.out.println("JAVA_OWNER_BENCH_PASS capacities=3 rounds=600000 samples=60000");
    }
}
