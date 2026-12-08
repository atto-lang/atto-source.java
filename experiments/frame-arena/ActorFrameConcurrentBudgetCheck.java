package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Concurrent component test; actual actor carrier admission is not exercised. */
final class ActorFrameConcurrentBudgetCheck {
    private static final int ROUNDS = 2000, WORKERS = 4;
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static final class Budget {
        private long used;
        synchronized void charge(long n) {
            if (n > 32 - used) throw new IllegalStateException("runtime quota");
            used += n;
        }
        synchronized void refund(long n) { check(n <= used); used -= n; }
        synchronized long used() { return used; }
    }
    private static void sync(CyclicBarrier b) throws Exception { b.await(10, TimeUnit.SECONDS); }
    public static void main(String[] args) throws Exception {
        var budget = new Budget();
        var ledgers = new ActorChargeLedger[] {new ActorChargeLedger(24), new ActorChargeLedger(24)};
        var arenas = new ActorFrameArena[WORKERS];
        for (int i=0;i<WORKERS;i++) {
            var owner = ExecutionContext.actor(20,1,30,i/2,1,0,0).allocationDomain();
            arenas[i] = new ActorFrameArena(owner,4,32,ledgers[i/2],budget::charge,budget::refund);
        }
        var b = new CyclicBarrier(WORKERS+1);
        var wins = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(WORKERS)) {
            Future<?>[] tasks = new Future<?>[WORKERS];
            for (int i=0;i<WORKERS;i++) {
                final int id=i;
                tasks[i]=pool.submit(() -> {
                    var a=arenas[id];
                    for (int r=0;r<ROUNDS;r++) {
                        var e=a.newSynchronousExecution();
                        var f=a.pushInitialized(e,8,new byte[]{(byte)id});
                        a.suspend(e,f);
                        sync(b); sync(b);
                        a.resume(e,f);
                        check(a.read(e,f,0,1)[0]==(byte)id);
                        try { a.push(e,8); throw new AssertionError("over-admission"); }
                        catch (IllegalStateException expected) { /* full aggregate budget */ }
                        sync(b); sync(b);
                        if ((id&1)==0) a.cancel(e);
                        sync(b); sync(b);
                        var extra=a.newSynchronousExecution();
                        try { a.push(extra,8); wins.incrementAndGet(); }
                        catch (IllegalStateException expected) { /* aggregate quota */ }
                        sync(b); sync(b);
                        a.cancel(extra); a.cancel(e);
                        sync(b); sync(b);
                    }
                    return null;
                });
            }
            for (int r=0;r<ROUNDS;r++) {
                sync(b); check(budget.used()==32); check(ledgers[0].remaining()==8&&ledgers[1].remaining()==8); sync(b);
                sync(b); check(budget.used()==32); sync(b);
                sync(b); check(budget.used()==16); check(ledgers[0].remaining()==16&&ledgers[1].remaining()==16); wins.set(0); sync(b);
                sync(b); check(wins.get()==2&&budget.used()==32);
                check(ledgers[0].used(ActorChargeLedger.Kind.FRAME)+ledgers[1].used(ActorChargeLedger.Kind.FRAME)==32); sync(b);
                sync(b); check(budget.used()==0&&ledgers[0].remaining()==24&&ledgers[1].remaining()==24);
                for (var a:arenas) check(a.usedBytes()==0&&a.liveFrames()==0&&!a.isPoisoned()); sync(b);
            }
            for (var task:tasks) task.get(10,TimeUnit.SECONDS);
        }
        for (var a:arenas) a.retireQuiesced();
        System.out.printf("rounds=%d workers=4 actors=2 admitted=%d full_denials=%d refill_denials=%d zero_settlements=%d PASS%n",ROUNDS,ROUNDS*6,ROUNDS*4,ROUNDS*2,ROUNDS);
    }
}
