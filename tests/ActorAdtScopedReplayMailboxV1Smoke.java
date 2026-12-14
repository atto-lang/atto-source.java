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
        System.out.println("JAVA_SCOPED_REPLAY_PASS races=128");
    }
}
