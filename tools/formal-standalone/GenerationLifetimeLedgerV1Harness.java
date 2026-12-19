package dev.oreslang.compiler;

import java.util.List;

import static dev.oreslang.compiler.GenerationLifetimeLedgerV1.*;

/** Reference uses scalar counters and booleans, not opaque handle identity. */
final class GenerationLifetimeLedgerV1Harness {
    private static final List<Descriptor> DESCRIPTORS = List.of(
            new Descriptor(0, Kind.SHARED), new Descriptor(0, Kind.EXCLUSIVE));
    private static final int ACTIONS = 12, LENGTH = 5;
    private static long accepted, denied;
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("generation ledger mismatch");
    }
    private static final class Ref {
        long ownerEpoch, firstOwner, firstLoan;
        final long[] epoch = new long[2];
        boolean live;
        final boolean[] held = new boolean[2];
        boolean owner(long generation) { return live && generation != 0 && generation == ownerEpoch; }
        boolean loan(int slot,long generation) {
            return live && held[slot] && generation != 0 && generation == epoch[slot];
        }
        boolean step(int action) {
            switch(action) {
                case 0 -> {
                    if (live || ownerEpoch == 2) return false;
                    live=true; ownerEpoch++;
                    if(firstOwner==0)firstOwner=ownerEpoch;
                }
                case 1 -> {
                    if(!live||held[0]||held[1])return false;
                    live=false;
                }
                case 2 -> { return live&&!held[1]; }
                case 3,4 -> {
                    int s=action-3;
                    if(!live||held[s]||held[1]||(s==1&&held[0])||epoch[s]==2)return false;
                    held[s]=true;epoch[s]++;
                    if(s==0&&firstLoan==0)firstLoan=epoch[s];
                }
                case 5,6 -> {
                    int s=action-5;
                    if(!loan(s,epoch[s]))return false;
                    held[s]=false;
                }
                case 7 -> { return loan(0,epoch[0]); }
                case 8 -> { return owner(firstOwner)&&!held[1]; }
                case 9 -> { return loan(0,firstLoan); }
                case 10 -> { return !held[0]&&!held[1]; }
                case 11 -> { return !live&&!held[0]&&!held[1]; }
                default -> throw new AssertionError();
            }
            return true;
        }
        Snapshot snapshot() {
            return new Snapshot(List.of(ownerEpoch),List.of(epoch[0],epoch[1]),live?1:0,
                    (held[0]?1:0)|(held[1]?2:0));
        }
    }
    private static void history(int code) {
        var ref=new Ref();
        var actual=new GenerationLifetimeLedgerV1(1,DESCRIPTORS,2);
        OwnerToken current=null, first=null;
        LoanToken[] loans=new LoanToken[2];
        LoanToken firstLoan=null;
        for(int i=0;i<LENGTH;i++) {
            int action=code%ACTIONS; code/=ACTIONS;
            Snapshot before=actual.snapshot();
            boolean want=ref.step(action),got=true;
            try {
                switch(action) {
                    case 0 -> { current=actual.create(0); if(first==null)first=current; }
                    case 1 -> actual.retire(current);
                    case 2 -> actual.readOwner(current);
                    case 3,4 -> {
                        int slot=action-3;
                        loans[slot]=actual.borrow(current,slot);
                        if(slot==0&&firstLoan==null)firstLoan=loans[slot];
                    }
                    case 5,6 -> actual.release(loans[action-5]);
                    case 7 -> actual.readLoan(loans[0]);
                    case 8 -> actual.readOwner(first);
                    case 9 -> actual.readLoan(firstLoan);
                    case 10 -> actual.suspend();
                    case 11 -> actual.finish();
                    default -> throw new AssertionError();
                }
            } catch(IllegalArgumentException ex) {
                require(ex.getMessage().startsWith("E_GENERATION_LIFETIME_V1:"));
                got=false;
            }
            require(want==got);
            require(ref.snapshot().equals(actual.snapshot()));
            if(!got) { require(before.equals(actual.snapshot())); denied++; }
            else accepted++;
        }
    }
    private static void reject(GenerationLifetimeLedgerV1 ledger,Runnable action) {
        var before=ledger.snapshot();
        try { action.run(); throw new AssertionError("expected rejection"); }
        catch(IllegalArgumentException ex) {
            require(ex.getMessage().startsWith("E_GENERATION_LIFETIME_V1:"));
        }
        require(before.equals(ledger.snapshot()));
    }
    public static void main(String[] args) {
        int histories=1;
        for(int i=0;i<LENGTH;i++)histories*=ACTIONS;
        for(int h=0;h<histories;h++)history(h);
        var a=new GenerationLifetimeLedgerV1(2,List.of(
                new Descriptor(0,Kind.SHARED),new Descriptor(0,Kind.SHARED),
                new Descriptor(0,Kind.EXCLUSIVE),new Descriptor(1,Kind.EXCLUSIVE)),2);
        var b=new GenerationLifetimeLedgerV1(2,List.of(
                new Descriptor(0,Kind.SHARED)),2);
        var o=a.create(0); var foreign=b.create(0);
        reject(a,()->a.readOwner(foreign));
        var l=a.borrow(o,0); var foreignLoan=b.borrow(foreign,0);
        reject(a,()->a.readLoan(foreignLoan));
        var shared=a.borrow(o,1);
        reject(a,()->a.borrow(o,2));
        reject(a,()->a.retire(o));
        reject(a,a::suspend);
        a.readOwner(o); a.readLoan(l); a.readLoan(shared);
        a.release(l); a.release(shared);
        var l2=a.borrow(o,0);
        require(l2.generation()==2);
        reject(a,()->a.release(l));
        reject(a,()->a.readLoan(l));
        a.readLoan(l2); a.release(l2);
        reject(a,()->a.borrow(o,0));
        var exclusive=a.borrow(o,2);
        reject(a,()->a.readOwner(o));
        var other=a.create(1);
        var independent=a.borrow(other,3);
        reject(a,()->a.borrow(o,3));
        a.readLoan(independent); a.release(independent); a.retire(other);
        a.release(exclusive); a.retire(o);
        var o2=a.create(0);
        require(o2.generation()==2);
        reject(a,()->a.readOwner(o));
        reject(a,()->a.borrow(o,1));
        reject(a,()->a.retire(o));
        reject(a,()->a.readLoan(l2));
        a.readOwner(o2); a.retire(o2);
        reject(a,()->a.create(0));
        a.finish();
        require(histories==248832&&accepted+denied==(long)histories*LENGTH);
        System.out.printf("GENERATION_LIFETIME_V1_PASS histories=%d steps=%d accepted=%d denied=%d directed=15%n",
                histories,accepted+denied,accepted,denied);
    }
}
