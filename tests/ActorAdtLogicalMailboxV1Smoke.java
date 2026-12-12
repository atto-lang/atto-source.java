package dev.oreslang.runtime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashSet;
import static dev.oreslang.runtime.ActorAdtDataWireV1.*;

public final class ActorAdtLogicalMailboxV1Smoke {
    static void check(boolean b, String why) { if (!b) throw new AssertionError(why); }
    static void deny(Runnable r) { try { r.run(); } catch (IllegalArgumentException | IllegalStateException | NullPointerException e) { return; } throw new AssertionError("expected denial"); }
    public static void main(String[] args) throws Exception {
        try (var m = new ActorAdtLogicalMailboxV1(3, 265)) {
            Value a = new SomeOk(42), b = new SomeErr("é"), c = new None();
            m.admitTurnAtomic(new Value[]{a,b,c});
            var before=m.snapshot();
            deny(()->m.admit(c)); check(before.equals(m.snapshot()),"slot rejection changed state");
            var x=m.pollDispatch(); var y=m.pollDispatch(); var z=m.pollDispatch();
            check(x.value().equals(a)&&y.value().equals(b)&&z.value().equals(c),"typed FIFO");
            check(m.snapshot().retainedMessages()==3,"dispatch prematurely refunded");
            m.complete(y.sequence()); deny(()->m.complete(y.sequence()));
            check(m.snapshot().retainedMessages()==2,"completion credit");
            m.complete(x.sequence());m.complete(z.sequence());
            check(m.snapshot().retainedBytes()==0,"byte credit");
            var clean=m.snapshot();
            deny(()->m.admitTurnAtomic(new Value[]{a,null}));
            check(clean.equals(m.snapshot()),"invalid batch published prefix");
            deny(()->m.admitTurnAtomic(new Value[]{a,new SomeErr("x".repeat(256))}));
            check(clean.equals(m.snapshot()),"over-budget batch published prefix");
            m.admit(new SomeErr("x".repeat(256)));
            var full=m.snapshot();deny(()->m.admit(c));check(full.equals(m.snapshot()),"byte cap");
        }
        try(var m=new ActorAdtLogicalMailboxV1(128,1920)) {
            var count=new AtomicInteger(); var failure=new AtomicReference<Throwable>();
            Runnable worker=()->{try{for(int i=0;i<128;i++){try{m.admit(new SomeOk(Thread.currentThread().getId()*1000+i));count.incrementAndGet();}catch(IllegalStateException full){}}}catch(Throwable t){failure.set(t);}};
            var a=new Thread(worker);var b=new Thread(worker);a.start();b.start();a.join();b.join();
            check(failure.get()==null&&count.get()==128,"concurrent admission");
            var seen=new HashSet<Long>();ActorAdtLogicalMailboxV1.Dispatch d;
            while((d=m.pollDispatch())!=null){check(seen.add(((SomeOk)d.value()).value()),"duplicate");m.complete(d.sequence());}
            check(seen.size()==128&&m.snapshot().retainedBytes()==0,"delivery credits");
            m.admit(new None());m.close();check(m.snapshot().retainedMessages()==0,"close discard");deny(()->m.admit(new None()));
        }
        System.out.println("JAVA_ADT_LOGICAL_MAILBOX_PASS|batch=yes|concurrent=256|admitted=128|guest=no");
    }
}
