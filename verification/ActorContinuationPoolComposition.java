package dev.oreslang.runtime;

import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Test-only trusted host adapter, not an integrated production allocator. */
public final class ActorContinuationPoolComposition {
    private static final long[][] COST = {{Long.MIN_VALUE, 1L}, {Long.MAX_VALUE, -2L}};
    private static final boolean[] SELECT = {true, true};
    private static final class FailedRelease extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static long[] read(MultiPoolReservationLedgerV1 pool) {
        long[] out = new long[2];
        require(pool.snapshot_into(out), "snapshot");
        return out;
    }
    private static void expect(MultiPoolReservationLedgerV1 pool, long[] expected) {
        require(Arrays.equals(read(pool), expected), "two-pool vector conservation");
    }
    private static final class Model {
        boolean queued = true, ordinary, sealed, failed;
        int calls, drops;
        int act(int kind, boolean source, boolean fail) {
            if (kind >= 2) {
                ordinary = true;
                if (kind == 3) sealed = true;
                return 0;
            }
            if (!queued) return kind == 0 ? 1 : 0;
            queued = false;
            if (kind == 0 && !sealed && (source || !ordinary)) calls++;
            drops++;
            failed = fail;
            return fail ? 2 : 0;
        }
        boolean held() { return queued || failed; }
    }
    private static void check(ActorContinuationLedger[] ledgers, Model[] m,
            MultiPoolReservationLedgerV1 pool, int[] calls, int[] drops) {
        long[] expected = {0,0};
        for (int i=0;i<2;i++) {
            var s=ledgers[i].snapshot();
            require(s.queued()==(m[i].queued?1:0) && s.running()==(m[i].failed?1:0),"physical debt");
            require(s.generation()==(m[i].ordinary?2:1),"seal generation");
            require(ledgers[i].retirementReady()==(m[i].sealed&&!m[i].held()),"physical readiness");
            require(ledgers[i].hasReleaseFailure()==m[i].failed,"quarantine");
            require(calls[i]==m[i].calls && drops[i]==m[i].drops,"callback/release counts");
            if(m[i].held()) for(int k=0;k<2;k++) expected[k]+=COST[i][k];
        }
        expect(pool,expected);
        for(int k=0;k<2;k++){
            long[] request={0,0};request[k]=1;
            long token=pool.reserve(SELECT,request);
            require((token!=0)==(expected[k]!=-1L),"unsigned capacity probe");
            if(token!=0){require(pool.acknowledge_reclaim(token),"probe refund");require(!pool.acknowledge_reclaim(token),"probe replay");}
            expect(pool,expected);
        }
    }
    private static void await(CountDownLatch latch) {
        try { require(latch.await(5,TimeUnit.SECONDS),"release timeout"); }
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    private static void race(boolean fail) throws Exception {
        var pool=new MultiPoolReservationLedgerV1(new long[]{-1L,-1L},2);
        var a=new ActorContinuationLedger(1);var b=new ActorContinuationLedger(1);
        long ta=pool.reserve(SELECT,COST[0]),tb=pool.reserve(SELECT,COST[1]);
        require(ta!=0&&tb!=0,"reserve");
        var entered=new CountDownLatch(1);var finish=new CountDownLatch(1);
        var failure=new AtomicReference<Throwable>();
        var first=a.admit(ActorContinuationLedger.Lane.ORDINARY,()->{},()->{
            entered.countDown();await(finish);
            if(fail)throw new FailedRelease();
            require(pool.acknowledge_reclaim(ta),"release A");
        });
        var peer=b.admit(ActorContinuationLedger.Lane.SOURCE_TASK,()->{},()->require(pool.acknowledge_reclaim(tb),"release B"));
        var worker=new Thread(()->{try{first.run();}catch(Throwable e){failure.set(e);}});
        worker.setDaemon(true);worker.start();
        try{
            await(entered);a.sealAll();first.close();expect(pool,new long[]{-1L,-1L});
            require(!a.retirementReady(),"release still running");
            b.sealOrdinary();peer.run();b.sealAll();
            require(b.retirementReady(),"peer failed to retire");
            expect(pool,COST[0]);
            require(!pool.acknowledge_reclaim(tb),"peer refund replay");
        }finally{finish.countDown();worker.join(5000);}
        require(!worker.isAlive(),"stranded release");
        require(fail?failure.get() instanceof FailedRelease:failure.get()==null,"release outcome");
        require(a.retirementReady()==!fail,"actor readiness after release");
        expect(pool,fail?COST[0]:new long[]{0,0});
    }
    public static void main(String[] args) throws Exception {
        long histories=0,steps=0;
        for(int mask=0;mask<4;mask++){
            final int failureMask=mask;
            for(int word=0;word<4096;word++){
                var pool=new MultiPoolReservationLedgerV1(new long[]{-1L,-1L},3);
                var ledgers=new ActorContinuationLedger[]{new ActorContinuationLedger(1),new ActorContinuationLedger(1)};
                var model=new Model[]{new Model(),new Model()};
                var receipts=new ActorContinuationLedger.Admission[2];
                int[] calls={0,0},drops={0,0};
                long[] tokens={pool.reserve(SELECT,COST[0]),pool.reserve(SELECT,COST[1])};
                require(tokens[0]!=0&&tokens[1]!=0&&tokens[0]!=tokens[1],"initial reservations");
                for(int i=0;i<2;i++){
                    final int id=i;
                    receipts[i]=ledgers[i].admit(i==0?ActorContinuationLedger.Lane.ORDINARY:ActorContinuationLedger.Lane.SOURCE_TASK,
                        ()->calls[id]++,()->{
                            drops[id]++;
                            if((failureMask&(1<<id))!=0)throw new FailedRelease();
                            require(pool.acknowledge_reclaim(tokens[id]),"physical reclaim receipt");
                        });
                }
                int code=word;
                for(int j=0;j<4;j++){
                    int op=code%8;code/=8;int id=op%2,kind=op/2;
                    int expected=model[id].act(kind,id==1,(mask&(1<<id))!=0),actual=0;
                    try{
                        switch(kind){
                            case 0 -> receipts[id].run();
                            case 1 -> receipts[id].close();
                            case 2 -> ledgers[id].sealOrdinary();
                            case 3 -> ledgers[id].sealAll();
                            default -> throw new AssertionError("op");
                        }
                    }catch(FailedRelease e){actual=2;}
                    catch(IllegalStateException e){require(e.getMessage().contains("receipt replay"),"unexpected exception");actual=1;}
                    require(actual==expected,"transition outcome");
                    check(ledgers,model,pool,calls,drops);steps++;
                }
                histories++;
            }
        }
        require(histories==16384&&steps==65536,"exact census");
        race(false);race(true);
        System.out.println("JAVA_CONTINUATION_POOL_PASS histories=16384 operations=65536 capacity_probes=131072 release_races=2");
    }
}
