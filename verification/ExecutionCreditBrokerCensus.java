package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import static dev.oreslang.runtime.ExecutionCreditBrokerV1.Lane.*;
import static dev.oreslang.runtime.ExecutionCreditBrokerV1.Status.*;

public final class ExecutionCreditBrokerCensus {
    private static void need(boolean ok) { if (!ok) throw new AssertionError("credit invariant"); }
    private static final ExecutionCreditBrokerV1.Lane[] LANES = {SHARED, PRIVATE, UNTRUSTED, CONTROL};
    private static ExecutionCreditBrokerV1.Status retry(Supplier<ExecutionCreditBrokerV1.Status> f) {
        for (int i=0;i<100000;i++) { var s=f.get(); if(s!=BUSY)return s; Thread.yield(); }
        throw new AssertionError("contention did not settle");
    }
    private static void race(Runnable... work) throws Exception {
        var start = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        Thread[] threads = new Thread[work.length];
        for(int i=0;i<work.length;i++) {
            Runnable task=work[i];
            threads[i]=new Thread(()->{
                try { start.await(); task.run(); }
                catch(Throwable e) { failure.compareAndSet(null,e); }
            });
            threads[i].setDaemon(true); threads[i].start();
        }
        start.countDown();
        for(var t:threads){t.join(5000);need(!t.isAlive());}
        if(failure.get()!=null)throw new AssertionError(failure.get());
    }
    public static void main(String[] args) throws Exception {
        int cases=0;
        for(int cap=1;cap<=4;cap++)for(int mask=0;mask<16;mask++){
            int used=Integer.bitCount(mask);if(used>cap)continue;
            for(boolean pending:new boolean[]{false,true})for(int lane=0;lane<4;lane++){
                var b=new ExecutionCreditBrokerV1(cap);
                for(int j=0;j<4;j++)if((mask&(1<<j))!=0)need(b.tryAcquire(LANES[j]).status()==OK);
                need(b.setControlPending(pending)==OK);
                boolean allow=(mask&(1<<lane))==0&&used<cap&&(!pending||lane==3||used+1<cap);
                var got=b.tryAcquire(LANES[lane]);
                need((got.status()==OK)==allow&&(got.lease()!=null)==allow);
                need(b.snapshot().used()==used+(allow?1:0));cases++;
            }
        }
        need(cases==376);
        var a=new ExecutionCreditBrokerV1(1);var b=new ExecutionCreditBrokerV1(1);
        var old=a.tryAcquire(SHARED).lease();var foreign=b.tryAcquire(SHARED).lease();
        need(a.tryAcquire(null).status()==DENIED&&a.cancel(null)==DENIED);
        need(a.cancel(foreign)==DENIED&&a.retire(foreign,true)==DENIED);
        need(a.cancel(old)==OK&&a.cancel(old)==DENIED&&a.retire(old,false)==DENIED);
        need(a.snapshot().used()==1&&a.setControlPending(true)==OK);
        need(a.tryAcquire(CONTROL).status()==DENIED&&a.retire(old,true)==OK);
        need(a.retire(old,true)==DENIED&&a.tryAcquire(PRIVATE).status()==DENIED);
        need(a.retire(a.tryAcquire(CONTROL).lease(),true)==OK&&a.setControlPending(false)==OK);
        var next=a.tryAcquire(SHARED).lease();need(a.retire(old,true)==DENIED);
        need(a.retire(next,true)==OK&&b.retire(foreign,true)==OK);
        var limited=new ExecutionCreditBrokerV1(1,2);
        for(long i=1;i<=2;i++){var l=limited.tryAcquire(SHARED).lease();need(l.epochBits()==i&&limited.retire(l,true)==OK);}
        need(limited.tryAcquire(SHARED).status()==DENIED);
        for(int round=0;round<128;round++){
            var broker=new ExecutionCreditBrokerV1(2);
            var l=broker.tryAcquire(SHARED).lease();var peer=broker.tryAcquire(PRIVATE).lease();
            var results=new ExecutionCreditBrokerV1.Status[3];
            race(()->results[0]=retry(()->broker.retire(l,true)),
                 ()->results[1]=retry(()->broker.retire(l,true)),
                 ()->results[2]=retry(()->broker.cancel(l)));
            need((results[0]==OK&&results[1]==DENIED)||(results[1]==OK&&results[0]==DENIED));
            need(results[2]==OK||results[2]==DENIED);
            need(broker.snapshot().used()==1&&broker.retire(l,true)==DENIED);
            need(broker.retire(peer,true)==OK&&broker.snapshot().used()==0);
        }
        for(int cap=1;cap<=4;cap++)for(int round=0;round<32;round++){
            var broker=new ExecutionCreditBrokerV1(cap);
            var results=new ExecutionCreditBrokerV1.Admission[4];Runnable[] tasks=new Runnable[4];
            for(int i=0;i<4;i++){int index=i;tasks[i]=()->{
                var status=retry(()->{var got=broker.tryAcquire(LANES[index]);results[index]=got;return got.status();});
                need(status==OK||status==DENIED);
            };}
            race(tasks);int count=0;
            for(var result:results)if(result.lease()!=null){count++;need(result.status()==OK);}
            need(count==cap&&broker.snapshot().used()==cap);
            for(var result:results)if(result.lease()!=null)need(broker.retire(result.lease(),true)==OK);
            need(broker.snapshot().used()==0);
        }
        System.out.println("JAVA_CREDIT_PASS cases=376 retirement_races=128 admission_races=128");
    }
}
