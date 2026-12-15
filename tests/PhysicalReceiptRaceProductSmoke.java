package dev.oreslang.runtime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
public final class PhysicalReceiptRaceProductSmoke {
    static void need(boolean ok){if(!ok)throw new AssertionError("physical arbitration");}
    public static void main(String[] args)throws Exception{
        try(var executor=Executors.newFixedThreadPool(3)){
            for(int round=0;round<256;round++){
                var r=new PoolRetirementRegistryV1(1,8,2,8,2);
                var old=r.enroll_physical();need(old!=null&&r.settle_physical(old));
                var t=r.enroll_physical();var peer=r.enroll_physical();need(t!=null&&peer!=null);
                r.close();var gate=new CountDownLatch(1);
                var c=executor.submit(()->{need(gate.await(5,TimeUnit.SECONDS));return r.cancel_physical(t);});
                var s=executor.submit(()->{need(gate.await(5,TimeUnit.SECONDS));return r.settle_physical(t);});
                var q=executor.submit(()->{need(gate.await(5,TimeUnit.SECONDS));return r.quarantine_physical(t);});
                gate.countDown();c.get(5,TimeUnit.SECONDS);
                boolean settled=s.get(5,TimeUnit.SECONDS),quarantined=q.get(5,TimeUnit.SECONDS);
                need(settled!=quarantined&&!r.settle_physical(old)&&!r.try_retire());
                var snap=r.physical_snapshot();need(snap.live()==1&&snap.cancelled()==0&&snap.quarantine()==(quarantined?1:0)&&snap.failed()==quarantined);
                need(!r.cancel_physical(t)&&!r.settle_physical(t)&&!r.quarantine_physical(t));
                need(r.settle_physical(peer)==settled&&r.try_retire()==settled);
            }
        }
        System.out.println("PHYSICAL_RACE_PRODUCT_PASS races=256 stale=256 peer=256");
    }
}
