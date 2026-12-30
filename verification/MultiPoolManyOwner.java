import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Trusted host ledger regression. Reflection seeds an isolated process only. */
public final class MultiPoolManyOwner {
    static void need(boolean v) { if(!v) throw new AssertionError("ledger invariant"); }
    static void usage(MultiPoolReservationLedgerV1 l, long a, long b) {
        long[] out = new long[2]; need(l.snapshot_into(out) && Arrays.equals(out,new long[]{a,b}));
    }
    static void phase(CyclicBarrier b) throws Exception { b.await(10,TimeUnit.SECONDS); }
    public static void main(String[] args) throws Exception {
        boolean[] selected={true,true}; long[] amount={8,16};
        int cases=0, attempts=0, grants=0, denials=0;
        for(int n:new int[]{4,8,16,32}) {
            var pool=Executors.newFixedThreadPool(n);
            try {
                for(int a:new int[]{0,1,8,32}) for(int b:new int[]{0,1,8,32}) {
                    var l=new MultiPoolReservationLedgerV1(new long[]{8L*a,16L*b},16);
                    var other=new MultiPoolReservationLedgerV1(new long[]{128,256},16);
                    long[] foreign=new long[16];for(int i=0;i<16;i++){foreign[i]=other.reserve(selected,amount);need(foreign[i]!=0);}
                    var barrier=new CyclicBarrier(n+1);long[] receipts=new long[n];
                    var jobs=new ArrayList<Future<?>>();
                    for(int i=0;i<n;i++) {final int k=i;jobs.add(pool.submit(()->{
                        phase(barrier);long t=l.reserve(selected,amount);receipts[k]=t;
                        phase(barrier);phase(barrier);
                        if(t!=0){need(!other.acknowledge_reclaim(t));need(l.acknowledge_reclaim(t));}
                        phase(barrier);phase(barrier);
                        if(t!=0)need(!l.acknowledge_reclaim(t));
                        phase(barrier);return null;
                    }));}
                    phase(barrier);phase(barrier);
                    int count=0;for(long t:receipts)if(t!=0)count++;
                    need(count==Math.min(Math.min(n,16),Math.min(a,b)));usage(l,8L*count,16L*count);
                    phase(barrier);phase(barrier);usage(l,0,0);
                    long next=l.reserve(selected,amount);need((next!=0)==(count>0));
                    phase(barrier);phase(barrier);
                    for(var job:jobs)job.get(10,TimeUnit.SECONDS);
                    usage(l,next==0?0:8,next==0?0:16);if(next!=0)need(l.acknowledge_reclaim(next));
                    usage(l,0,0);usage(other,128,256);for(long t:foreign)need(other.acknowledge_reclaim(t));usage(other,0,0);
                    cases++;attempts+=n;grants+=count;denials+=n-count;
                }
            } finally {pool.shutdownNow();}
        }
        var full=new MultiPoolReservationLedgerV1(new long[]{-1L,-1L},2);
        long max=full.reserve(selected,new long[]{-1L,-1L});need(max!=0);
        need(full.reserve(selected,new long[]{1,0})==0&&full.reserve(selected,new long[]{0,1})==0);
        need(full.acknowledge_reclaim(max));usage(full,0,0);
        need(cases==64&&attempts==960&&grants==148&&denials==812);
        // Seed once, after all previous reservations have settled. No reset/reuse.
        var field=MultiPoolReservationLedgerV1.class.getDeclaredField("NEXT");field.setAccessible(true);
        var issuer=(AtomicLong)field.get(null);issuer.set(-127L);
        var pool=Executors.newFixedThreadPool(16);
        var issued=new ConcurrentLinkedQueue<Long>();var start=new CountDownLatch(1);
        try {
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<16;i++)jobs.add(pool.submit(()->{
                var l=new MultiPoolReservationLedgerV1(new long[]{8,16},1);start.await();
                for(int j=0;j<16;j++){long t=l.reserve(selected,amount);if(t!=0){issued.add(t);need(l.acknowledge_reclaim(t));}usage(l,0,0);}return null;
            }));
            start.countDown();for(var job:jobs)job.get(10,TimeUnit.SECONDS);
        }finally{pool.shutdownNow();}
        need(issued.size()==127&&new HashSet<>(issued).size()==127&&issuer.get()==0);
        for(long t=-127;t!=0;t++)need(issued.contains(t));
        var retired=new MultiPoolReservationLedgerV1(new long[]{8,16},1);need(retired.reserve(selected,amount)==0);usage(retired,0,0);
        System.out.printf("JAVA_VECTOR_MANY_PASS cases=%d attempts=%d grants=%d denied=%d stale=%d foreign=%d issuer_attempts=256 issuer_grants=127 issuer_denied=129%n",cases,attempts,grants,denials,grants,grants);
    }
}
