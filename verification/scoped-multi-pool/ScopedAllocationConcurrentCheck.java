package dev.atto.runtime.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Test-only cleanup observer; no segment escapes from the production API. */
public final class ScopedAllocationConcurrentCheck {
    static void need(boolean ok) { if (!ok) throw new AssertionError("FFM charge invariant"); }
    static void usage(MultiPoolReservationLedgerV1 ledger, long a, long b) {
        long[] out = new long[2];
        need(ledger.snapshot_into(out) && Arrays.equals(out, new long[]{a,b}));
    }
    static void phase(CyclicBarrier barrier) {
        try { barrier.await(5, TimeUnit.SECONDS); }
        catch (Exception e) { throw new AssertionError("rendezvous failed", e); }
    }
    static void denied(Runnable op) {
        try { op.run(); throw new AssertionError("foreign access accepted"); }
        catch (IllegalStateException expected) { /* required */ }
    }
    public static void main(String[] args) throws Exception {
        var field = MultiPoolScopedAllocationV1.class.getDeclaredField("arena");
        field.setAccessible(true);
        boolean[] both = {true,true};
        long[] request = {8,16};
        var pool = Executors.newSingleThreadExecutor();
        int cases=0, callbacks=0, probes=0, rollbacks=0, readmitted=0, foreign=0;
        try {
            for (long a=1;a<=8;a++) for (long b=1;b<=8;b++) {
                final long pa=a,pb=b;
                var ledger = new MultiPoolReservationLedgerV1(new long[]{a+8,b+16},4);
                long peer=ledger.reserve(both,new long[]{a,b});need(peer!=0);
                var barrier=new CyclicBarrier(2);
                var exposed=new AtomicReference<MultiPoolScopedAllocationV1>();
                Future<?> job=pool.submit(()->{
                    try (var scope=MultiPoolScopedAllocationV1.try_open(ledger,both,request)) {
                        need(scope!=null);scope.write(0,7,(byte)41);scope.write(1,15,(byte)42);
                        need(scope.read(0,7)==41&&scope.read(1,15)==42);
                        Arena arena=(Arena)field.get(scope);
                        // Test-only callback inside actual confined Arena.close().
                        MemorySegment.NULL.reinterpret(0,arena,ignored->{
                            phase(barrier);phase(barrier);
                            usage(ledger,pa+8,pb+16);
                        });
                        exposed.set(scope);phase(barrier);phase(barrier);
                    }
                    return null;
                });
                phase(barrier);usage(ledger,a+8,b+16);
                var scope=exposed.get();need(scope!=null);
                denied(scope::close);denied(()->scope.read(0,0));foreign+=2;
                need(ledger.reserve(new boolean[]{true,false},new long[]{1,0})==0);
                need(ledger.reserve(new boolean[]{false,true},new long[]{0,1})==0);probes+=2;
                phase(barrier);phase(barrier); // actual cleanup callback is now waiting
                usage(ledger,a+8,b+16);
                need(ledger.reserve(new boolean[]{true,false},new long[]{1,0})==0);
                need(ledger.reserve(new boolean[]{false,true},new long[]{0,1})==0);probes+=2;
                phase(barrier);job.get(10,TimeUnit.SECONDS);callbacks++;
                usage(ledger,a,b);
                for(int fail=1;fail<=2;fail++) {
                    need(MultiPoolScopedAllocationV1.open(ledger,both,request,fail)==null);
                    usage(ledger,a,b);rollbacks++;
                }
                try(var replacement=MultiPoolScopedAllocationV1.try_open(ledger,both,request)) {
                    need(replacement!=null);usage(ledger,a+8,b+16);readmitted++;
                }
                usage(ledger,a,b);need(ledger.acknowledge_reclaim(peer));usage(ledger,0,0);cases++;
            }
        } finally {pool.shutdownNow();}
        need(cases==64&&callbacks==64&&probes==256&&rollbacks==128&&readmitted==64&&foreign==128);
        System.out.printf("FFM_CONCURRENT_PASS cases=%d callbacks=%d denied=%d rollbacks=%d readmitted=%d foreign=%d%n",cases,callbacks,probes,rollbacks,readmitted,foreign);
    }
}
