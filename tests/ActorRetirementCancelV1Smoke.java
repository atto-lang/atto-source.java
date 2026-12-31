package dev.oreslang.runtime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ActorRetirementCancelV1Smoke {
    static void check(boolean ok){if(!ok)throw new AssertionError("cancel invariant");}
    static void deny(Runnable f){try{f.run();}catch(IllegalStateException e){check("obligation".equals(e.getMessage()));return;}throw new AssertionError("expected denial");}
    static void race(Runnable... tasks) throws Exception {
        var go=new CountDownLatch(1);var error=new AtomicReference<Throwable>();var threads=new Thread[tasks.length];
        for(int i=0;i<tasks.length;i++){var task=tasks[i];threads[i]=new Thread(()->{try{go.await();task.run();}catch(Throwable e){error.compareAndSet(null,e);}});threads[i].start();}
        go.countDown();for(var t:threads)t.join();if(error.get()!=null)throw new AssertionError(error.get());
    }
    public static void main(String[] args) throws Exception {
        for(int i=0;i<512;i++){
            var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var t=l.launch_io(h);var other=new ActorRetirementLedgerV1(1).begin_handler();
            deny(()->l.request_cancel(h));deny(()->l.request_cancel(other));l.close();l.finish_handler(h);
            var wins=new AtomicInteger();var duplicates=new AtomicInteger();Runnable cancel=()->{if(l.request_cancel(t))wins.incrementAndGet();else duplicates.incrementAndGet();};
            race(cancel,cancel);check(wins.get()==1&&duplicates.get()==1&&l.stats().io()==1&&!l.try_retire());
            l.complete_io(t);deny(()->l.request_cancel(t));deny(()->l.complete_io(t));check(l.stats().callbacks()==1&&!l.try_retire());
            l.start_callback(t);check(!l.try_retire());l.finish_handler(t);check(l.try_retire());deny(()->l.request_cancel(t));
        }
        for(int i=0;i<512;i++){
            var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var t=l.launch_io(h);l.close();l.finish_handler(h);
            var outcomes=new AtomicInteger();race(()->{try{check(l.request_cancel(t));outcomes.incrementAndGet();}catch(IllegalStateException e){check("obligation".equals(e.getMessage()));outcomes.incrementAndGet();}},()->l.complete_io(t),()->check(!l.try_retire()));
            check(outcomes.get()==1&&l.stats().io()==0&&l.stats().callbacks()==1&&!l.try_retire());l.start_callback(t);l.finish_handler(t);check(l.try_retire());
        }
        System.out.println("JAVA_CANCEL_PASS|duplicate_races=512|completion_races=512");
    }
}
