package dev.oreslang.runtime;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.oreslang.runtime.ActorAdtDataWireV1.*;
public final class ActorAdtScopedReplayMailboxV1Smoke {
    static void check(boolean b){if(!b)throw new AssertionError("scoped replay invariant");}
    static void deny(Runnable r){try{r.run();}catch(IllegalArgumentException|IllegalStateException e){return;}throw new AssertionError("expected denial");}
    static ActorAdtScopedReplayMailboxV1.Id id(long seq,long gen){return new ActorAdtScopedReplayMailboxV1.Id(1,1,seq,2,gen);}
    static ActorAdtScopedReplayMailboxV1.Head head(long seq,long gen){return new ActorAdtScopedReplayMailboxV1.Head(id(seq,gen),new None());}
    public static void main(String[] args)throws Exception {
        try(var m=new ActorAdtScopedReplayMailboxV1(2,1,2,14,3)){
            m.admit(id(2,1),new None());m.admit(id(1,1),new None());
            deny(()->m.admit(id(3,1),new None()));
            var before=m.snapshot();
            check(m.replayPoll(head(1,1))==null&&m.replayPoll(head(2,2))==null);
            check(m.replayPoll(new ActorAdtScopedReplayMailboxV1.Head(id(2,1),new SomeOk(1)))==null);
            check(before.equals(m.snapshot())&&head(2,1).equals(m.replayHead()));
            var first=m.replayPoll(head(2,1));
            check(first!=null&&m.snapshot().retainedMessages()==2);
            deny(()->m.admit(id(3,1),new None()));
            // Structural equality is not a completion capability.
            var forged=new ActorAdtScopedReplayMailboxV1.Receipt(first.physicalSequence(),first.head());
            check(first.equals(forged)&&first!=forged);
            deny(()->m.complete(forged));
            try(var peer=new ActorAdtScopedReplayMailboxV1(2,1,2,14,3)){
                peer.admit(id(2,1),new None());
                var peerReceipt=peer.replayPoll(head(2,1));
                check(first.equals(peerReceipt));
                deny(()->m.complete(peerReceipt));
                deny(()->peer.complete(first));
                check(peer.snapshot().retainedMessages()==1);
                peer.complete(peerReceipt);
            }
            check(m.snapshot().retainedMessages()==2);
            m.complete(first);deny(()->m.complete(first));deny(()->m.admit(id(2,1),new None()));
            m.admit(id(3,1),new None());
            var second=m.replayPoll(head(1,1));check(second!=null);m.complete(second);
            var third=m.replayPoll(head(3,1));check(third!=null);m.complete(third);
            check(m.snapshot().retainedBytes()==0);deny(()->m.admit(id(4,1),new None()));
        }
        for(int i=0;i<128;i++){
            try(var m=new ActorAdtScopedReplayMailboxV1(2,2,1,7,2)){
                deny(()->m.admit(id(1,1),new None()));m.admit(id(1,2),new None());
                var observed=m.replayHead();var count=new AtomicInteger();
                var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
                Runnable r=()->{try{var receipt=m.replayPoll(observed);if(receipt!=null){count.incrementAndGet();m.complete(receipt);}}catch(Throwable t){failure.set(t);}};
                var a=new Thread(r);var b=new Thread(r);a.start();b.start();a.join();b.join();
                check(failure.get()==null&&count.get()==1&&m.snapshot().retainedBytes()==0);
            }
        }
        schedule();
        System.out.println("JAVA_SCOPED_REPLAY_PASS races=128");
    }

    static ActorAdtScopedReplayMailboxV1.Scheduler session(){
        var a=id(1,1);
        var b=new ActorAdtScopedReplayMailboxV1.Id(1,1,2,3,1);
        return new ActorAdtScopedReplayMailboxV1.Scheduler(java.util.List.of(
            new ActorAdtScopedReplayMailboxV1.Scheduler.Scope(3,1,1,7,2,java.util.List.of(
                new ActorAdtScopedReplayMailboxV1.Head(b,new None()))),
            new ActorAdtScopedReplayMailboxV1.Scheduler.Scope(2,1,1,7,2,java.util.List.of(
                new ActorAdtScopedReplayMailboxV1.Head(a,new None())))),2);
    }
    static void schedule(){
        var a=id(1,1);var b=new ActorAdtScopedReplayMailboxV1.Id(1,1,2,3,1);
        for(var order:java.util.List.of(java.util.List.of(a,b),java.util.List.of(b,a))){
            try(var s=session()){
                check(s.enabled().equals(java.util.List.of(a,b)));
                var first=s.step(0,s.enabled(),order.getFirst(),new None());
                var second=s.step(1,s.enabled(),order.getLast(),new None());
                deny(()->s.complete(new ActorAdtScopedReplayMailboxV1.Receipt(first.physicalSequence(),first.head())));
                s.complete(first);s.complete(second);s.finish();check(s.consumed()==2);
                deny(s::finish);
            }
        }
        try(var s=session()){
            var trap=new java.util.AbstractList<ActorAdtScopedReplayMailboxV1.Id>(){
                public int size(){deny(s::close);return 2;}
                public ActorAdtScopedReplayMailboxV1.Id get(int i){deny(s::finish);return i==0?a:b;}
            };
            var first=s.step(0,trap,a,new None());s.complete(first);
            var second=s.step(1,s.enabled(),b,new None());s.complete(second);s.finish();
        }
        for(int i=0;i<4;i++){
            try(var s=session()){
                final int mode=i;
                deny(()->s.step(mode==0?1:0,mode==1?java.util.List.of(a):java.util.List.of(a,b),
                    mode==2?id(9,1):a,mode==3?new SomeOk(1):new None()));
                check(s.consumed()==0);deny(()->s.step(0,java.util.List.of(a,b),a,new None()));deny(s::finish);
            }
        }
        try(var s=session()){
            var first=s.step(0,s.enabled(),a,new None());s.complete(first);
            s.step(1,s.enabled(),b,new None());deny(s::finish); // uncompleted receipt
        }
        System.out.println("JAVA_SCOPED_SCHEDULER_PASS orders=2");
    }
}
