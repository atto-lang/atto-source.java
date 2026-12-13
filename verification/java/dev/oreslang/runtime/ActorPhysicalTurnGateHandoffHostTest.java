package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ActorPhysicalTurnGateHandoffHostTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static void await(CountDownLatch latch){
        try{check(latch.await(5,TimeUnit.SECONDS));}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    public static void main(String[] args)throws Exception{
        // Submitted but never invoked: no dependence on executor shutdownNow replay.
        var gate=new ActorPhysicalTurnGate(4,4);var region=new ReusableLongStateRegion(1);
        var submitted=new ArrayList<Runnable>();var rejected=new AtomicInteger();var runs=new AtomicInteger();
        for(int i=0;i<8;i++)gate.dispatchPinned(region,runs::incrementAndGet,submitted::add,e->rejected.incrementAndGet());
        check(gate.admitted()==4&&gate.queued()==4&&region.activePins()==8&&submitted.size()==4);
        region.beginRetire();gate.close();gate.close();
        check(gate.admitted()==0&&gate.queued()==0&&region.activePins()==0&&rejected.get()==8);
        check(region.tryClose());for(var r:submitted){r.run();r.run();}check(runs.get()==0&&rejected.get()==8);
        try(var pool=Executors.newFixedThreadPool(2)){
            var running=new ActorPhysicalTurnGate(1,2);var pinned=new ReusableLongStateRegion(1);
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var done=new CountDownLatch(1);
            var denied=new AtomicInteger();
            try{
                running.dispatchPinned(pinned,()->{entered.countDown();await(release);done.countDown();},pool::execute,e->{throw new AssertionError(e);});
                await(entered);running.dispatchPinned(pinned,()->{throw new AssertionError();},pool::execute,e->denied.incrementAndGet());
                pinned.beginRetire();running.close();check(denied.get()==1&&running.admitted()==1&&pinned.activePins()==1&&!pinned.tryClose());
            }finally{release.countDown();}
            await(done);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(running.admitted()!=0&&System.nanoTime()<until)Thread.yield();
            check(running.admitted()==0&&pinned.activePins()==0&&pinned.tryClose());
            // Close while the submitter is stalled, followed by a throw and replay.
            var stalled=new ActorPhysicalTurnGate(1,1);var pinned2=new ReusableLongStateRegion(1);
            var exposed=new CountDownLatch(1);var resume=new CountDownLatch(1);var late=new AtomicReference<Runnable>();
            var count=new AtomicInteger();
            var submitting=pool.submit(()->stalled.dispatchPinned(pinned2,()->{throw new AssertionError();},r->{late.set(r);exposed.countDown();await(resume);throw new RejectedExecutionException("late throw");},e->count.incrementAndGet()));
            try{await(exposed);stalled.close();check(count.get()==1&&stalled.admitted()==0&&pinned2.activePins()==0);}
            finally{resume.countDown();}
            submitting.get(5,TimeUnit.SECONDS);late.get().run();check(count.get()==1&&pinned2.tryClose());
            // Actual entry/close races on independent gates; every record settles once.
            for(int i=0;i<2000;i++){
                var g=new ActorPhysicalTurnGate(1,1);var p=new ReusableLongStateRegion(1);
                var callback=new AtomicReference<Runnable>();var finished=new AtomicInteger();var refused=new AtomicInteger();
                g.dispatchPinned(p,finished::incrementAndGet,callback::set,e->refused.incrementAndGet());
                var start=new CountDownLatch(1);
                var a=pool.submit(()->{await(start);callback.get().run();});
                var b=pool.submit(()->{await(start);g.close();});
                start.countDown();a.get(5,TimeUnit.SECONDS);b.get(5,TimeUnit.SECONDS);
                callback.get().run();check(finished.get()+refused.get()==1&&g.admitted()==0&&p.activePins()==0&&p.tryClose());
            }
        }
        // Preserve FIFO successor, stale replay and failed submission semantics.
        var fifo=new ActorPhysicalTurnGate(1,3);var trace=new ArrayList<Integer>();var wrappers=new ArrayList<Runnable>();
        fifo.dispatch(()->trace.add(1),wrappers::add,e->{throw new AssertionError(e);});
        fifo.dispatch(()->trace.add(2),r->{throw new RejectedExecutionException();},e->{trace.add(-2);throw new AssertionError();});
        fifo.dispatch(()->trace.add(3),wrappers::add,e->{throw new AssertionError(e);});
        wrappers.get(0).run();wrappers.get(0).run();check(wrappers.size()==2&&fifo.admitted()==1);wrappers.get(1).run();
        check(trace.equals(java.util.List.of(1,-2,3))&&fifo.admitted()==0);fifo.close();
        var inline=new ActorPhysicalTurnGate(1,1);
        try{inline.dispatch(()->{throw new IllegalArgumentException("callback");},Runnable::run,e->{throw new AssertionError(e);});throw new AssertionError();}
        catch(IllegalArgumentException e){check(e.getMessage().equals("callback"));}
        check(inline.admitted()==0);inline.close();
        System.out.println("GATE_HANDOFF_PASS 2000 close/entry races; dropped handoffs, retained running pins, late throw, FIFO and replay");
    }
}
