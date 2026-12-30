package dev.oreslang.runtime;
import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import dev.atto.runtime.memory.MultiPoolScopedAllocationV1;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Two independently retained callbacks; native scope remains owner-confined. */
public final class TwoContinuationConfinedScopeCheck {
    static final long[] FULL={4,3},ZERO={0,0};
    static final boolean[] BOTH={true,true};
    static final class BodyFailure extends RuntimeException{private static final long serialVersionUID=1;}
    static final class ReleaseFailure extends RuntimeException{private static final long serialVersionUID=1;}
    static void req(boolean b,String why){if(!b)throw new AssertionError(why);}
    static void await(CountDownLatch l){try{req(l.await(5,TimeUnit.SECONDS),"timeout");}catch(InterruptedException ex){Thread.currentThread().interrupt();throw new AssertionError(ex);}}
    static void balance(MultiPoolReservationLedgerV1 pool,long[] want){long[] got=new long[2];req(pool.snapshot_into(got)&&Arrays.equals(got,want),"balance");}
    static void charged(MultiPoolReservationLedgerV1 pool){balance(pool,FULL);req(pool.reserve(new boolean[]{true,false},new long[]{1,0})==0,"pool0");req(pool.reserve(new boolean[]{false,true},new long[]{0,1})==0,"pool1");}
    static void run(int first,boolean early,int failure)throws InterruptedException{
        var pool=new MultiPoolReservationLedgerV1(FULL,3);var g=new ActorContinuationLedger(3);
        var entered=new CountDownLatch(2);var queuedRelease=new CountDownLatch(1);
        var body=new CountDownLatch[]{new CountDownLatch(1),new CountDownLatch(1)};
        var releasing=new CountDownLatch[]{new CountDownLatch(1),new CountDownLatch(1)};
        var release=new CountDownLatch[]{new CountDownLatch(1),new CountDownLatch(1)};
        var unexpected=new AtomicReference<Throwable>();
        try(var scope=MultiPoolScopedAllocationV1.try_open(pool,BOTH,FULL)){
            req(scope!=null,"scope");scope.write(0,0,(byte)41);scope.write(1,0,(byte)42);
            var tickets=new ActorContinuationLedger.Admission[2];var workers=new Thread[2];
            for(int i=0;i<2;i++){
                final int n=i;
                tickets[i]=g.admit(ActorContinuationLedger.Lane.ORDINARY,()->{
                    try{scope.read(n,0);throw new AssertionError("foreign read");}catch(IllegalStateException ex){req("foreign thread".equals(ex.getMessage()),"foreign read diagnostic");}
                    entered.countDown();await(body[n]);if(n==first&&failure==1)throw new BodyFailure();
                },()->{releasing[n].countDown();await(release[n]);if(n==first&&failure==2)throw new ReleaseFailure();});
                workers[i]=new Thread(()->{try{tickets[n].run();req(n!=first||failure==0,"missing expected failure");}
                    catch(BodyFailure ex){if(n!=first||failure!=1)unexpected.set(ex);}
                    catch(ReleaseFailure ex){if(n!=first||failure!=2)unexpected.set(ex);}
                    catch(Throwable ex){unexpected.set(ex);}});
                workers[i].setDaemon(true);
            }
            var q=g.admit(ActorContinuationLedger.Lane.ORDINARY,()->{throw new AssertionError("queued callback ran");},queuedRelease::countDown);
            for(var w:workers)w.start();
            try{
                await(entered);req(g.snapshot().running()==2&&g.snapshot().queued()==1,"two running");
                charged(pool);
                if(early){g.sealAll();q.close();await(queuedRelease);}
                tickets[first].close();body[first].countDown();await(releasing[first]);
                req(g.snapshot().running()==2&&!g.retirementReady(),"release debt");charged(pool);
                release[first].countDown();workers[first].join(5000);req(!workers[first].isAlive(),"first join");
                req(g.snapshot().running()==(failure==2?2:1)&&!g.retirementReady(),"remaining debt");charged(pool);
                if(!early){g.sealAll();q.close();await(queuedRelease);}
                tickets[1-first].close();body[1-first].countDown();await(releasing[1-first]);
                charged(pool);req(!g.retirementReady(),"second release debt");
                release[1-first].countDown();workers[1-first].join(5000);req(!workers[1-first].isAlive(),"second join");
                req(unexpected.get()==null,"worker failure");
                req(g.hasReleaseFailure()==(failure==2)&&g.retirementReady()==(failure!=2),"quarantine");
                req(scope.read(0,0)==41&&scope.read(1,0)==42,"confined owner still holds backing");
                charged(pool);
                // The injected release failure concerns a callback's code lease,
                // not the separate confined FFM scope. Explicit owner disposal
                // must not clear the callback ledger's quarantine.
            }finally{for(var l:body)l.countDown();for(var l:release)l.countDown();for(var w:workers)w.join(5000);}
        }
        balance(pool,ZERO);req(g.retirementReady()==(failure!=2),"quarantine after owner scope disposal");
        long next=pool.reserve(BOTH,FULL);req(next!=0&&pool.acknowledge_reclaim(next),"readmission");balance(pool,ZERO);
    }
    public static void main(String[] args)throws Exception{int cases=0;for(int i=0;i<16;i++)for(int first=0;first<2;first++)for(boolean early:new boolean[]{false,true})for(int f=0;f<3;f++){run(first,early,f);cases++;}req(cases==192,"census");System.out.println("JAVA_TWO_CONFINED_CONTINUATION_PASS cases=192 quarantine=64");}
}
