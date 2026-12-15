package dev.oreslang.runtime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
public final class PhysicalReceiptRaceProductSmoke {
    static void need(boolean ok){if(!ok)throw new AssertionError("physical arbitration");}

    static void observer_races(java.util.concurrent.ExecutorService executor)throws Exception{
        for(int round=0;round<128;round++){
            var r=new PoolRetirementRegistryV1(1,8,2,8,1);
            var p=r.register(1,8);var h=r.begin_handler();var t=r.enroll_physical();need(t!=null);
            var w=r.launch(p,h);w.run(b->b.put(0,(byte)42));r.close();r.finish_handler(h);
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var result=executor.submit(()->w.settle((b,e)->{
                entered.countDown();need(release.await(5,TimeUnit.SECONDS));need(e==null&&b.get(0)==42);
            }));
            try{
                need(entered.await(5,TimeUnit.SECONDS));need(r.settle_physical(t));need(!r.try_retire());
                var s=r.snapshot();need(!s.retired()&&s.io_bytes()==8&&s.pools().get(0).leased()==1&&s.pools().get(0).storage_bytes()==8);
                var ph=r.physical_snapshot();need(ph.live()==0&&ph.cancelled()==0&&ph.quarantine()==0&&!ph.failed());
            }finally{release.countDown();}
            need(result.get(5,TimeUnit.SECONDS)==null&&r.try_retire());
            var s=r.snapshot();need(s.retired()&&s.io_bytes()==0&&s.pools().get(0).storage_bytes()==0);
            need(!r.settle_physical(t));
        }
        for(boolean quarantine:new boolean[]{false,true})for(int round=0;round<128;round++){
            var r=new PoolRetirementRegistryV1(1,8,2,8,1);var t=r.enroll_physical();need(t!=null&&r.cancel_physical(t));
            r.close();need(!r.try_retire());var gate=new CountDownLatch(1);
            var terminal=executor.submit(()->{need(gate.await(5,TimeUnit.SECONDS));return quarantine?r.quarantine_physical(t):r.settle_physical(t);});
            var observer=executor.submit(()->{need(gate.await(5,TimeUnit.SECONDS));boolean done=r.try_retire();
                if(done){var s=r.physical_snapshot();need(s.live()==0&&s.cancelled()==0&&s.quarantine()==0&&!s.failed()&&r.snapshot().retired());}return done;});
            gate.countDown();need(terminal.get(5,TimeUnit.SECONDS));boolean observed=observer.get(5,TimeUnit.SECONDS);
            if(quarantine)need(!observed);
            need(r.try_retire()==!quarantine&&r.try_retire()==!quarantine&&r.snapshot().retired()==!quarantine);
            need(!r.settle_physical(t)&&!r.quarantine_physical(t));
        }
        System.out.println("RETIREMENT_OBSERVER_PASS callback=128 terminal=256");
    }

    public static void main(String[] args)throws Exception{
        try(var executor=Executors.newFixedThreadPool(3)){
            observer_races(executor);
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
