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
        Receipt issued;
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
        if(e.issued!=null||!e.head.value().equals(ActorAdtDataWireV1.decode(poll.envelope().payload())))
            throw new IllegalStateException("mapping mismatch");
        return e.head;
    }
    public synchronized Receipt replayPoll(Head expected) {
        if(expected==null)return null;
        var poll=inner.peekDispatchOutcome();
        if(poll.status()!=LogicalActorProxyMailboxV1.DispatchStatus.MESSAGE)return null;
        var e=entry(poll.envelope().messageSequence());
        if(e.issued!=null||!e.head.equals(expected))return null;
        byte[] frame=ActorAdtDataWireV1.encode(e.head.value());
        var receipt=new Receipt(e.serial,e.head);
        if(inner.replayPollDispatch(e.serial,frame)==null)return null;
        e.issued=receipt;
        return receipt;
    }
    public synchronized void complete(Receipt receipt) {
        Objects.requireNonNull(receipt);
        for(int i=0;i<active.length;i++){
            Entry e=active[i];
            if(e!=null&&e.issued==receipt){
                inner.complete(e.serial);active[i]=null;return;
            }
        }
        throw new IllegalArgumentException("completion identity");
    }
    synchronized LogicalActorProxyMailboxV1.Snapshot snapshot(){return inner.snapshot();}
    @Override public synchronized void close(){inner.close();java.util.Arrays.fill(active,null);}

    /** Exclusive preloaded host scheduler; physical completion remains separate.
     * No actual guest dispatcher, timer, or production authority is implied. */
    public static final class Scheduler implements AutoCloseable {
        public record Scope(long receiver,long incarnation,int slots,int bytes,int budget,
                            java.util.List<Head> messages) {}
        private final java.util.List<ActorAdtScopedReplayMailboxV1> boxes=new java.util.ArrayList<>();
        private final int expected;
        private int consumed;
        private boolean failed,finished,busy,closed;

        public Scheduler(java.util.List<Scope> scopes,int expectedSteps) {
            if(scopes.size()<1||scopes.size()>64||expectedSteps<0||expectedSteps>65536)
                throw new IllegalArgumentException("schedule bounds");
            expected=expectedSteps;
            var receivers=new HashSet<Long>();
            try {
                for(var scope:scopes){
                    if(!receivers.add(scope.receiver())||scope.messages().size()>scope.slots())
                        throw new IllegalArgumentException("schedule scope");
                    var box=new ActorAdtScopedReplayMailboxV1(scope.receiver(),scope.incarnation(),
                        scope.slots(),scope.bytes(),scope.budget());
                    boxes.add(box);
                    for(var head:scope.messages())box.admit(head.id(),head.value());
                }
            } catch(RuntimeException|Error e){close();throw e;}
        }
        private void ready(){
            if(busy)throw new IllegalStateException("reentrant schedule");
            if(failed)throw new IllegalStateException("poisoned schedule");
            if(finished||closed)throw new IllegalStateException("finished schedule");
        }
        private static int compare(Id a,Id b){
            long[] aa={a.sender(),a.senderIncarnation(),a.sequence(),a.receiver(),a.receiverIncarnation()};
            long[] bb={b.sender(),b.senderIncarnation(),b.sequence(),b.receiver(),b.receiverIncarnation()};
            for(int i=0;i<aa.length;i++){
                int c=Long.compareUnsigned(aa[i],bb[i]);if(c!=0)return c;
            }
            return 0;
        }
        private java.util.List<Head> heads(){
            var heads=new java.util.ArrayList<Head>();
            for(var box:boxes){var head=box.replayHead();if(head!=null)heads.add(head);}
            heads.sort((a,b)->compare(a.id(),b.id()));
            return heads;
        }
        public synchronized java.util.List<Id> enabled(){
            ready();return heads().stream().map(Head::id).toList();
        }
        public synchronized int consumed(){return consumed;}
        public synchronized Receipt step(int ordinal,java.util.List<Id> expectedEnabled,Id selected,
                                         ActorAdtDataWireV1.Value value){
            ready();busy=true;
            try{
                if(ordinal!=consumed||ordinal>=expected||expectedEnabled.size()>boxes.size())
                    throw new IllegalStateException("ordinal or bounds");
                // A hostile custom List can execute callbacks; the busy fence
                // prevents nested mutation while the expected list is copied.
                var supplied=java.util.List.copyOf(expectedEnabled);
                var heads=heads();
                if(!heads.stream().map(Head::id).toList().equals(supplied))
                    throw new IllegalStateException("enabled set");
                var head=heads.stream().filter(h->h.id().equals(selected)).findFirst()
                    .orElseThrow(()->new IllegalStateException("choice"));
                if(!head.value().equals(value))throw new IllegalStateException("payload");
                var box=boxes.stream().filter(b->b.receiver==selected.receiver()&&
                    b.incarnation==selected.receiverIncarnation()).findFirst().orElseThrow();
                var receipt=box.replayPoll(head);
                if(receipt==null)throw new IllegalStateException("dispatch");
                consumed++;return receipt;
            }catch(RuntimeException|Error e){failed=true;throw e;}
            finally{busy=false;}
        }
        public synchronized void complete(Receipt receipt){
            ready();Objects.requireNonNull(receipt);
            var id=receipt.head().id();
            var box=boxes.stream().filter(b->b.receiver==id.receiver()&&b.incarnation==id.receiverIncarnation())
                .findFirst().orElseThrow(()->new IllegalArgumentException("completion scope"));
            box.complete(receipt);
        }
        public synchronized void finish(){
            ready();
            if(consumed!=expected||boxes.stream().anyMatch(b->b.snapshot().retainedMessages()!=0||
                b.snapshot().retainedBytes()!=0)){
                failed=true;throw new IllegalStateException("incomplete schedule");
            }
            finished=true;
        }
        @Override public synchronized void close(){
            if(busy)throw new IllegalStateException("reentrant schedule");
            if(!closed){closed=true;for(var box:boxes)box.close();}
        }
    }
}
