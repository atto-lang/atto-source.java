package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Host-only identity/accounting regression; no physical reclamation claim. */
public final class ActorPooledAssociationSmoke {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("pool association invariant");
    }
    private static void denied(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("admission unexpectedly succeeded");
    }
    private static void settle(ActorPooledIoV1 work) {
        work.run(b -> { check(b.get(0) == 0); b.put(0, (byte) 42); });
        check(work.settle((b,e) -> check(e == null && b.get(0) == 42)) == null);
    }
    public static void main(String[] args) throws Exception {
        int cases=0;
        try (var executor=Executors.newFixedThreadPool(2)) {
            for (int mode=0; mode<8; mode++) for (int round=0; round<32; round++) {
                var pool=new ActorPooledIoV1.Pool(2,16);
                var a=new ActorRetirementLedgerV1(3,32);
                var b=new ActorRetirementLedgerV1(3,mode==1||mode==2?0:32);
                var ah=a.begin_handler(); var bh=b.begin_handler();
                if(mode==1) denied(() -> new ActorPooledIoV1(pool,b,bh));
                if(mode==3||mode==4) {
                    // Two concurrent successful admissions: same or different identities.
                    var gate=new CountDownLatch(1);
                    boolean mixed=mode==4;
                    var x=executor.submit(() -> {
                        check(gate.await(5,TimeUnit.SECONDS));
                        return new ActorPooledIoV1(pool,a,ah);
                    });
                    var y=executor.submit(() -> {
                        check(gate.await(5,TimeUnit.SECONDS));
                        return new ActorPooledIoV1(pool,mixed?b:a,mixed?bh:ah);
                    });
                    gate.countDown();
                    var first=x.get(5,TimeUnit.SECONDS);
                    var second=y.get(5,TimeUnit.SECONDS);
                    check(!pool.release_storage());
                    settle(first);settle(second);
                } else if(mode!=0) {
                    settle(new ActorPooledIoV1(pool,a,ah));
                    if(mode==2) denied(() -> new ActorPooledIoV1(pool,b,bh));
                    if(mode==5||mode==6) settle(new ActorPooledIoV1(pool,b,bh));
                    if(mode==6||mode==7) settle(new ActorPooledIoV1(pool,a,ah));
                }
                boolean exclusive=mode==1||mode==2||mode==3||mode==7;
                a.close();a.finish_handler(ah);b.close();b.finish_handler(bh);
                check(!pool.try_retire_after_storage_release(a));
                pool.close();check(pool.release_storage()&&pool.release_storage());
                check(!pool.try_retire_after_storage_release(null));
                check(!pool.try_retire_after_storage_release(b)&&!b.stats().retired());
                check(pool.try_retire_after_storage_release(a)==exclusive);
                check(a.stats().retired()==exclusive);
                check(pool.try_retire_after_storage_release(a)==exclusive);
                check(a.try_retire()&&b.try_retire()); // explicit ledger authority unchanged
                cases++;
            }
        }
        check(cases==256);
        System.out.println("JAVA_POOL_ASSOCIATION_PASS cases=256 guest=no");
    }
}
