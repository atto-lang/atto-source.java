package dev.oreslang.runtime;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

// Standalone host regression; no compiler, JUnit or Maven dependencies.
public final class CarrierPoolLifecycleProbe {
    static final int ROUNDS=32;
    static final long DEADLINE=5;
    static final ThreadFactory DAEMONS=r -> { Thread t=new Thread(r); t.setDaemon(true); return t; };
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static void await(CountDownLatch latch) {
        try { check(latch.await(DEADLINE,TimeUnit.SECONDS),"latch timeout"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    static void hold(CountDownLatch latch) {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(DEADLINE);
        boolean interrupted=false;
        try { for(;;) {
            long left=until-System.nanoTime();
            check(left>0,"hold timeout");
            try { check(latch.await(left,TimeUnit.NANOSECONDS),"hold timeout"); return; }
            catch(InterruptedException e) { interrupted=true; }
        }} finally { if(interrupted) Thread.currentThread().interrupt(); }
    }
    static void reject(Runnable action) {
        try { action.run(); throw new AssertionError("unexpected admission"); }
        catch(RejectedExecutionException expected) { }
    }
    static void finish(LocalityCarrierPool p) throws Exception {
        p.shutdownNow();
        check(p.awaitTermination(DEADLINE,TimeUnit.SECONDS),"termination timeout");
        check(p.liveCarriers()==0,"live carrier leak");
    }
    static void startup(int failAt,int kind) throws Exception {
        AtomicInteger made=new AtomicInteger(),ran=new AtomicInteger();
        LocalityCarrierPool p=new LocalityCarrierPool(3,8,r -> {
            int i=made.getAndIncrement();
            if(i!=failAt) return DAEMONS.newThread(r);
            if(kind==0) return null;
            if(kind==1) throw new IllegalStateException("injected factory failure");
            return new Thread(r) { @Override public synchronized void start() {
                throw new IllegalStateException("injected start failure");
            }};
        });
        try {
            reject(()->p.execute(ran::incrementAndGet));
            try { p.prestartAll(); throw new AssertionError("startup unexpectedly succeeded"); }
            catch(IllegalStateException expected) { }
            check(made.get()==failAt+1,"wrong failure index");
            reject(()->p.executeNear(ran::incrementAndGet,0));
            check(p.isShutdown(),"startup failure must STOP");
            check(p.awaitTermination(DEADLINE,TimeUnit.SECONDS),"startup rollback latch leak");
            check(p.liveCarriers()==0,"startup rollback reservation leak");
            check(ran.get()==0,"rejected work ran");
        } finally { finish(p); }
    }
    static final class Turn implements LocalityCarrierPool.DiscardableTurn {
        final AtomicInteger runs=new AtomicInteger(),discards=new AtomicInteger();
        final boolean fail;
        Turn(boolean fail) { this.fail=fail; }
        public void run() { runs.incrementAndGet(); }
        public void discard() { discards.incrementAndGet(); if(fail) throw new IllegalStateException("injected discard failure"); }
    }
    static void concurrentStop() throws Exception {
        LocalityCarrierPool p=new LocalityCarrierPool(2,12,DAEMONS,TimeUnit.SECONDS.toNanos(1),4);
        CountDownLatch entered=new CountDownLatch(2),release=new CountDownLatch(1),go=new CountDownLatch(1);
        ExecutorService callers=Executors.newFixedThreadPool(2, r -> {
            Thread t=DAEMONS.newThread(r); t.setUncaughtExceptionHandler((a,b)->{throw new IllegalStateException("injected report failure");}); return t;
        });
        try {
            check(p.prestartAll()==2,"prestart");
            for(int i=0;i<2;i++) p.execute(()->{entered.countDown();hold(release);});
            await(entered);
            List<Turn> accepted=new ArrayList<>();
            for(int i=0;i<12;i++) { Turn t=new Turn(i==0||i==7); accepted.add(t);p.executeNear(t,i<4?0:i<8?1:-1); }
            reject(()->p.execute(()->{}));
            Callable<List<Runnable>> stop=()->{await(go);return p.shutdownNow();};
            Future<List<Runnable>> a=callers.submit(stop),b=callers.submit(stop);
            go.countDown();
            Set<Runnable> unique=Collections.newSetFromMap(new IdentityHashMap<>());
            int count=0;
            for(Future<List<Runnable>> future:List.of(a,b)) for(Runnable x:future.get(DEADLINE,TimeUnit.SECONDS)) {
                check(unique.add(x),"duplicate drained identity");count++;
                check(x instanceof Turn&&((Turn)x).discards.get()==1,"caller returned before receipt");
            }
            check(count==accepted.size()&&unique.containsAll(accepted),"lost accepted identity");
            for(Turn t:accepted) check(t.runs.get()==0&&t.discards.get()==1,"guest run or duplicate discard");
            check(p.shutdownNow().isEmpty(),"repeat shutdown returned old work");
            reject(()->p.execute(()->{}));
        } finally { release.countDown();go.countDown();callers.shutdownNow();finish(p); }
    }
    static void callerLocalFence() throws Exception {
        LocalityCarrierPool p=new LocalityCarrierPool(1,1,DAEMONS);
        CountDownLatch running=new CountDownLatch(1),releaseRun=new CountDownLatch(1),
            discardEntered=new CountDownLatch(1),releaseDiscard=new CountDownLatch(1);
        ExecutorService callers=Executors.newFixedThreadPool(2,DAEMONS);
        AtomicInteger runs=new AtomicInteger(),receipts=new AtomicInteger();
        try {
            p.prestartAll();p.execute(()->{running.countDown();hold(releaseRun);});await(running);
            LocalityCarrierPool.DiscardableTurn task=new LocalityCarrierPool.DiscardableTurn() {
                public void run(){runs.incrementAndGet();}
                public void discard(){discardEntered.countDown();hold(releaseDiscard);receipts.incrementAndGet();}
            };
            p.execute(task);
            Future<List<Runnable>> first=callers.submit(p::shutdownNow);
            await(discardEntered);
            Future<List<Runnable>> second=callers.submit(p::shutdownNow);
            check(second.get(DEADLINE,TimeUnit.SECONDS).isEmpty(),"foreign drain identity");
            check(!first.isDone()&&receipts.get()==0,"early caller return");
            releaseDiscard.countDown();
            check(first.get(DEADLINE,TimeUnit.SECONDS).equals(List.of(task)),"wrong receipt owner");
            check(runs.get()==0&&receipts.get()==1,"incorrect physical receipt");
        } finally {releaseDiscard.countDown();releaseRun.countDown();callers.shutdownNow();finish(p);}
    }
    public static void main(String[] args) throws Exception {
        for(int i=0;i<3;i++) for(int k=0;k<3;k++) startup(i,k);
        for(int i=0;i<ROUNDS;i++) concurrentStop();
        callerLocalFence();
        System.out.println("ACTUAL_CARRIER_LIFECYCLE_PASS startup=9 concurrent_stop=32 caller_fence=1 retired=384");
    }
}
