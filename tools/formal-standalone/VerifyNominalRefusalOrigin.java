package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;

public final class VerifyNominalRefusalOrigin {
    private static final String PATH = "a".repeat(64), STALE = "b".repeat(64);
    private static void check(boolean value) {
        if (!value) throw new AssertionError("refusal origin invariant");
    }
    private static Token accepted(Admission a) {
        check(a instanceof Accepted);
        return ((Accepted)a).token();
    }
    private static void refused(Admission a, Refusal reason, Origin origin) {
        check(a instanceof Unadmitted);
        var r = (Unadmitted)a;
        check(r.reason()==reason && r.origin()==origin);
    }
    private static void finish(NominalOccurrenceLedgerV1 l, Token t, Channel channel, Key key) {
        check(l.claim(PATH,t,channel,key,3));
        check(l.discharge(PATH,t,key,3,Disposition.RECOVERED));
    }
    public static void main(String[] args) {
        var s = validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var foreignSnapshot = validate(STALE,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var handler = s.key(0);
        int cases=0;
        for (Channel pc: Channel.values()) for (Channel sc: Channel.values())
        for (int capacity=1;capacity<=4;capacity++) for (int round=0;round<100;round++) {
            var original = new Origin(pc,s.key(1),Payload.EXACT);
            var secondary = new Origin(sc,s.key(0),Payload.EXACT);
            var bad = new Origin(sc,foreignSnapshot.key(0),Payload.EXACT);
            var outOfRange = new Origin(sc,new Key(s.digest(),2),Payload.EXACT);
            var l = new NominalOccurrenceLedgerV1(s,PATH,capacity,capacity+1);
            var p = accepted(l.tryIssue(PATH,original));
            var other = new NominalOccurrenceLedgerV1(s,PATH,1,1);
            var foreign = accepted(other.tryIssue(PATH,original));
            refused(l.tryIssue(STALE,secondary),Refusal.INVALID_PATH,secondary);
            refused(l.tryIssue(PATH,bad),Refusal.INVALID_ORIGIN,bad);
            refused(l.tryIssue(PATH,outOfRange),Refusal.INVALID_ORIGIN,outOfRange);
            refused(l.tryIssue(PATH,null),Refusal.INVALID_ORIGIN,null);
            refused(l.tryIssueCleanup(STALE,p,secondary),Refusal.INVALID_PATH,secondary);
            refused(l.tryIssueCleanup(PATH,foreign,secondary),Refusal.INVALID_PRIMARY,secondary);
            refused(l.tryIssueCleanup(PATH,null,secondary),Refusal.INVALID_PRIMARY,secondary);
            refused(l.tryIssueCleanup(PATH,p,bad),Refusal.INVALID_ORIGIN,bad);
            check(l.issued()==1 && l.outstanding()==1 && l.origin(PATH,p)==original);
            var children=new Token[capacity-1];
            for(int i=0;i<children.length;i++) {
                children[i]=accepted(l.tryIssueCleanup(PATH,p,secondary));
                check(l.primary(PATH,children[i])==p && l.origin(PATH,children[i])==secondary);
            }
            var denied=l.tryIssueCleanup(PATH,p,secondary);
            refused(denied,Refusal.CAPACITY,secondary);
            check(l.issued()==capacity && l.outstanding()==capacity);
            check(l.origin(PATH,p)==original && l.effectiveChannel(PATH,p)==pc);
            for(Token c:children) { finish(l,c,sc,handler); check(l.retire(PATH,c)); }
            finish(l,p,pc,handler);
            refused(l.tryIssueCleanup(PATH,p,secondary),Refusal.PRIMARY_NOT_LIVE,secondary);
            check(l.retire(PATH,p));
            var next=accepted(l.tryIssue(PATH,((Unadmitted)denied).origin()));
            check(next.slot()==p.slot() && next.sequence()==capacity+1L);
            check(l.origin(PATH,next)==secondary && l.outstanding()==1);
            refused(l.tryIssueCleanup(PATH,p,secondary),Refusal.INVALID_PRIMARY,secondary);
            refused(l.tryIssueCleanup(PATH,next,secondary),Refusal.SEQUENCE_EXHAUSTED,secondary);
            refused(l.tryIssue(PATH,secondary),Refusal.SEQUENCE_EXHAUSTED,secondary);
            check(l.issued()==capacity+1L && l.outstanding()==1);
            finish(l,next,sc,handler);
            check(l.retire(PATH,next) && l.outstanding()==0);
            // A real cleanup retry must keep the original parent live and linked.
            var retry = new NominalOccurrenceLedgerV1(s,PATH,2,3);
            var rp = accepted(retry.tryIssue(PATH,original));
            var sibling = accepted(retry.tryIssue(PATH,original));
            var overflow = retry.tryIssueCleanup(PATH,rp,secondary);
            refused(overflow,Refusal.CAPACITY,secondary);
            finish(retry,sibling,pc,handler);
            check(retry.retire(PATH,sibling));
            var rc = accepted(retry.tryIssueCleanup(PATH,rp,((Unadmitted)overflow).origin()));
            check(retry.primary(PATH,rc)==rp && retry.origin(PATH,rc)==secondary);
            check(retry.outstanding()==2 && retry.issued()==3);
            finish(retry,rp,pc,handler);
            check(!retry.retire(PATH,rp));
            finish(retry,rc,sc,handler);
            check(retry.retire(PATH,rc) && retry.retire(PATH,rp));
            check(retry.outstanding()==0);
            cases++;
        }
        check(cases==3600);
        System.out.println("PASS 3600 refusal origin and retry cases; STRUCTURAL_ONLY");
    }
}
