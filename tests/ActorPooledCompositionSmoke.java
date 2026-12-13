package dev.oreslang.runtime;
import java.util.concurrent.*;
public final class ActorPooledCompositionSmoke {
    static void check(boolean ok){if(!ok)throw new AssertionError("pool composition");}
    static void deny(Runnable f){boolean hit=false;try{f.run();}catch(IllegalStateException e){hit=true;}check(hit);}
    static void expect(ActorPooledIoV1.Pool p,int free){
        var s=p.snapshot();check(s.capacity()==2&&s.extent()==16&&s.available()==free&&s.leased()==2-free&&s.storage_bytes()==32);
    }
    public static void main(String[] args)throws Exception{
        var pool=new ActorPooledIoV1.Pool(2,16);
        try(var executor=Executors.newSingleThreadExecutor()){
            for(int mode=0;mode<4;mode++)for(int round=0;round<64;round++){
                final int m=mode;
                var a=new ActorRetirementLedgerV1(3,16);var b=new ActorRetirementLedgerV1(3,16);
                var ah=a.begin_handler();var bh=b.begin_handler();expect(pool,2);
                var x=new ActorPooledIoV1(pool,a,ah);expect(pool,1);
                deny(()->new ActorPooledIoV1(pool,a,ah));expect(pool,1);
                var y=new ActorPooledIoV1(pool,b,bh);expect(pool,0);
                a.close();b.close();a.finish_handler(ah);b.finish_handler(bh);
                check(x.request_cancel()&&!x.request_cancel());
                x.run(v->v.put(0,(byte)42));y.run(v->v.put(0,(byte)17));
                expect(pool,0);check(!a.try_retire()&&!b.try_retire());
                var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
                var task=executor.submit(()->x.settle((v,e)->{
                    check(e==null&&v.get(0)==42);entered.countDown();check(release.await(5,TimeUnit.SECONDS));
                    check(v.get(0)==42);if((m&1)!=0)throw new IllegalArgumentException("callback");
                }));
                try{
                    check(entered.await(5,TimeUnit.SECONDS));expect(pool,0);
                    check(a.retirement_debt().handlers()==1&&a.io_budget().used()==16&&!a.try_retire());
                    if((m&2)!=0){check(y.settle((v,e)->check(e==null&&v.get(0)==17))==null);expect(pool,1);check(b.try_retire());}
                    deny(()->x.settle((v,e)->{}));
                }finally{release.countDown();}
                check((task.get(5,TimeUnit.SECONDS)!=null)==((m&1)!=0));check(a.try_retire());
                if((m&2)==0){expect(pool,1);check(!b.try_retire());check(y.settle((v,e)->check(e==null&&v.get(0)==17))==null);check(b.try_retire());}
                expect(pool,2);
                var fresh=new ActorRetirementLedgerV1(3,32);var h=fresh.begin_handler();
                var p=new ActorPooledIoV1(pool,fresh,h);var q=new ActorPooledIoV1(pool,fresh,h);expect(pool,0);
                ActorPooledIoV1.Operation zero=v->{for(int j=0;j<v.capacity();j++)check(v.get(j)==0);};
                p.run(zero);q.run(zero);check(p.settle((v,e)->{})==null&&q.settle((v,e)->{})==null);expect(pool,2);
                fresh.close();fresh.finish_handler(h);check(fresh.try_retire());
            }
        }
        check(!pool.release_storage());
        var ledger=new ActorRetirementLedgerV1(2,16);var h=ledger.begin_handler();
        var work=new ActorPooledIoV1(pool,ledger,h);
        pool.close();pool.close();
        var s=pool.snapshot();check(s.closed()&&!s.drained()&&s.leased()==1&&!pool.release_storage());
        deny(()->new ActorPooledIoV1(pool,ledger,h));
        ledger.close();ledger.finish_handler(h);work.run(v->v.put(0,(byte)9));
        check(work.settle((v,e)->check(e==null&&v.get(0)==9&&!pool.snapshot().drained()&&!pool.release_storage()&&!ledger.try_retire()))==null);
        s=pool.snapshot();check(s.closed()&&s.drained()&&s.storage_bytes()==32&&ledger.try_retire());
        check(pool.drain_status().drained());
        check(pool.release_storage()&&pool.release_storage());
        var zero=pool.snapshot();
        check(zero.closed()&&zero.drained()&&zero.capacity()==2&&zero.extent()==16&&zero.storage_bytes()==0);
        var peer=new ActorRetirementLedgerV1(2,16);var ph=peer.begin_handler();
        deny(()->new ActorPooledIoV1(pool,peer,ph));check(peer.io_budget().used()==0);
        peer.close();peer.finish_handler(ph);check(peer.try_retire());
        System.out.println("JAVA_POOL_RELEASE_PASS");
        System.out.println("POOLED_COMPOSITION_PASS cases=256 guest=no");
    }
}
