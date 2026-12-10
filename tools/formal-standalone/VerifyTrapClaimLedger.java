package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;

/** Independent finite transition table against the actual structural ledger. */
public final class VerifyTrapClaimLedger {
    static final String PATH = "a".repeat(64), STALE = "b".repeat(64);
    record Cell(State state, boolean converted) {}
    static void check(boolean ok) { if (!ok) throw new AssertionError("trap ledger mismatch"); }
    static List<Cell> cells(Channel ch) {
        var plain = List.of(new Cell(State.FRESH,false), new Cell(State.PENDING,false),
                new Cell(State.CLAIMED,false), new Cell(State.DISCHARGED,false));
        if (ch != Channel.THROW) return plain;
        var result = new java.util.ArrayList<>(plain);
        for (State state : List.of(State.PENDING,State.CLAIMED,State.DISCHARGED)) result.add(new Cell(state,true));
        return result;
    }
    static Channel effective(Channel ch, Cell c) { return c.converted() ? Channel.ERR : ch; }
    static void prepare(NominalClaimLedgerV1 l, int i, Cell c, Channel ch, Key key) {
        if (c.state() == State.FRESH) return;
        check(l.issue(PATH,i));
        if (c.converted()) check(l.trap(PATH,i));
        if (c.state() == State.PENDING) return;
        check(l.claim(PATH,i,effective(ch,c),key,3));
        if (c.state() == State.DISCHARGED) check(l.discharge(PATH,i,key,3,Disposition.RECOVERED));
    }
    static void verify(NominalClaimLedgerV1 l, int i, Cell c, Origin origin) {
        check(l.state(i)==c.state() && l.converted(i)==c.converted());
        check(l.origin(i).equals(origin) && l.effectiveChannel(i)==effective(origin.channel(),c));
        check(l.disposition(i)==(c.state()==State.DISCHARGED ? Disposition.RECOVERED : null));
    }
    static int live(Cell c) { return c.state()==State.PENDING || c.state()==State.CLAIMED ? 1 : 0; }
    public static void main(String[] args) {
        var s = validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        Key key = s.key(0);
        int cases=0, accepted=0, traps=0;
        for (Channel a : Channel.values()) for (Channel b : Channel.values())
        for (Cell ca : cells(a)) for (Cell cb : cells(b))
        for (int slot=0;slot<2;slot++) for (String pin : List.of(PATH,STALE))
        for (int op=0;op<6;op++) {
            Origin oa=new Origin(a,s.key(1),Payload.EXACT), ob=new Origin(b,s.key(1),Payload.EXACT);
            var l=new NominalClaimLedgerV1(s,PATH,List.of(oa,ob));
            prepare(l,0,ca,a,key); prepare(l,1,cb,b,key);
            Cell before=slot==0?ca:cb; Channel original=slot==0?a:b;
            Cell after=before; boolean want=false;
            if (pin.equals(PATH)) {
                if (op==0 && before.state()==State.FRESH) { want=true; after=new Cell(State.PENDING,false); }
                if (op==1 && before.state()==State.PENDING && original==Channel.THROW && !before.converted()) {
                    want=true; after=new Cell(State.PENDING,true);
                }
                if (op>=2 && op<=4 && before.state()==State.PENDING && Channel.values()[op-2]==effective(original,before)) {
                    want=true; after=new Cell(State.CLAIMED,before.converted());
                }
                if (op==5 && before.state()==State.CLAIMED) { want=true; after=new Cell(State.DISCHARGED,before.converted()); }
            }
            boolean got=switch(op) {
                case 0 -> l.issue(pin,slot);
                case 1 -> l.trap(pin,slot);
                case 2,3,4 -> l.claim(pin,slot,Channel.values()[op-2],key,3);
                case 5 -> l.discharge(pin,slot,key,3,Disposition.RECOVERED);
                default -> throw new AssertionError();
            };
            check(got==want); cases++; if(got)accepted++; if(got&&op==1)traps++;
            Cell na=slot==0?after:ca, nb=slot==1?after:cb;
            verify(l,0,na,oa); verify(l,1,nb,ob);
            check(l.outstanding()==live(na)+live(nb));
            if(op==1)check(l.outstanding()==live(ca)+live(cb));
        }
        check(cases==5400 && traps==30);
        System.out.printf("PASS %d transition cases, %d admitted, %d trap conversions; STRUCTURAL_ONLY%n",cases,accepted,traps);
    }
}
