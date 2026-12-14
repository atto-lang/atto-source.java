package dev.oreslang.runtime;

import java.util.HashSet;
import java.util.Objects;

/** Serialized trusted-host DST adapter; scheduler authentication and production
 * identity issuance/reclamation are outside this contract. Dispatch != completion. */
public final class ActorAdtScopedReplayMailboxV1 implements AutoCloseable {
    public record Id(long sender,long senderIncarnation,long sequence,long receiver,long receiverIncarnation) {}
    public record Head(Id id,ActorAdtDataWireV1.Value value) {}
    public record Receipt(long physicalSequence,Head head) {}
    private static final class Entry {
        final Head head;
        long serial;
        boolean dispatched;
        Entry(Head head) { this.head=head; }
    }
    private final LogicalActorProxyMailboxV1 inner;
    private final long receiver, incarnation;
    private final int budget;
    private final HashSet<Id> seen=new HashSet<>();
    private final Entry[] active;
    public ActorAdtScopedReplayMailboxV1(long receiver,long incarnation,int slots,int bytes,int budget) {
        if(receiver==0||incarnation==0||slots<1||slots>4096||bytes<7||bytes>4096*265||budget<1||budget>65536)
            throw new IllegalArgumentException("scope bounds");
        this.receiver=receiver;this.incarnation=incarnation;this.budget=budget;
        active=new Entry[slots];
        inner=new LogicalActorProxyMailboxV1(slots,Math.min(265,bytes),bytes);
    }
    public synchronized void admit(Id id,ActorAdtDataWireV1.Value value) {
        Objects.requireNonNull(id);
        if(id.sender()==0||id.senderIncarnation()==0||id.sequence()==0||
           id.receiver()!=receiver||id.receiverIncarnation()!=incarnation||seen.contains(id))
            throw new IllegalArgumentException("identity");
        if(seen.size()>=budget) throw new IllegalStateException("identity budget");
        int slot=0;while(slot<active.length&&active[slot]!=null)slot++;
        if(slot==active.length)throw new IllegalStateException("full");
        byte[] frame=ActorAdtDataWireV1.encode(value);
        Entry e=new Entry(new Head(id,value));
        seen.add(id);
        try { e.serial=inner.admit(frame).messageSequence();active[slot]=e; }
        catch(RuntimeException|Error failure) { seen.remove(id);throw failure; }
    }
    private Entry entry(long serial) {
        for(Entry e:active)if(e!=null&&e.serial==serial)return e;
        throw new IllegalStateException("missing mapping");
    }
    public synchronized Head replayHead() {
        var poll=inner.peekDispatchOutcome();
        if(poll.status()!=LogicalActorProxyMailboxV1.DispatchStatus.MESSAGE)return null;
        var e=entry(poll.envelope().messageSequence());
        if(e.dispatched||!e.head.value().equals(ActorAdtDataWireV1.decode(poll.envelope().payload())))
            throw new IllegalStateException("mapping mismatch");
        return e.head;
    }
    public synchronized Receipt replayPoll(Head expected) {
        if(expected==null)return null;
        var poll=inner.peekDispatchOutcome();
        if(poll.status()!=LogicalActorProxyMailboxV1.DispatchStatus.MESSAGE)return null;
        var e=entry(poll.envelope().messageSequence());
        if(e.dispatched||!e.head.equals(expected))return null;
        byte[] frame=ActorAdtDataWireV1.encode(e.head.value());
        var receipt=new Receipt(e.serial,e.head);
        if(inner.replayPollDispatch(e.serial,frame)==null)return null;
        e.dispatched=true;
        return receipt;
    }
    public synchronized void complete(Receipt receipt) {
        Objects.requireNonNull(receipt);
        for(int i=0;i<active.length;i++){
            Entry e=active[i];
            if(e!=null&&e.serial==receipt.physicalSequence()&&e.dispatched&&e.head.equals(receipt.head())){
                inner.complete(e.serial);active[i]=null;return;
            }
        }
        throw new IllegalArgumentException("completion identity");
    }
    synchronized LogicalActorProxyMailboxV1.Snapshot snapshot(){return inner.snapshot();}
    @Override public synchronized void close(){inner.close();java.util.Arrays.fill(active,null);}
}
