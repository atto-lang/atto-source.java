package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;

public final class VerifyNominalCleanupOccurrence {
    private static final String PATH = "a".repeat(64), STALE = "b".repeat(64);
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("cleanup occurrence invariant");
    }
    private static void finish(NominalOccurrenceLedgerV1 l, NominalOccurrenceLedgerV1.Token t,
                               Channel ch, Key handler) {
        check(l.claim(PATH,t,ch,handler,3));
        check(l.discharge(PATH,t,handler,3,Disposition.RECOVERED));
    }
    public static void main(String[] args) {
        var s = validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var h = s.key(0);
        int cases = 0;
        for (Channel primaryChannel : Channel.values())
        for (Channel secondaryChannel : Channel.values())
        for (boolean convert : List.of(false,true))
        for (boolean alreadyClaimed : List.of(false,true)) {
            if (convert && primaryChannel != Channel.THROW) continue;
            for (int repeat=0; repeat<100; repeat++) {
                var original = new Origin(primaryChannel,s.key(1),Payload.EXACT);
                var secondary = new Origin(secondaryChannel,s.key(0),Payload.EXACT);
                var l = new NominalOccurrenceLedgerV1(s,PATH,3,4);
                var primary = l.issue(PATH,original);
                Channel effective = convert ? Channel.ERR : primaryChannel;
                if (convert) check(l.trap(PATH,primary));
                if (alreadyClaimed) check(l.claim(PATH,primary,effective,h,3));
                var other = new NominalOccurrenceLedgerV1(s,PATH,3,1);
                var foreign = other.issue(PATH,original);
                check(l.issueCleanup(PATH,foreign,secondary)==null);
                check(l.issueCleanup(STALE,primary,secondary)==null);
                check(l.issueCleanup(PATH,null,secondary)==null);
                check(l.issued()==1 && l.outstanding()==1);
                var child = l.issueCleanup(PATH,primary,secondary);
                check(child!=primary && l.primary(PATH,child)==primary);
                check(l.origin(PATH,primary).equals(original));
                check(l.origin(PATH,child).equals(secondary));
                check(l.effectiveChannel(PATH,primary)==effective);
                check(l.state(PATH,primary)==(alreadyClaimed?State.CLAIMED:State.PENDING));
                var nested = l.issueCleanup(PATH,child,secondary);
                check(l.primary(PATH,nested)==child && l.outstanding()==3);
                check(l.issueCleanup(PATH,primary,secondary)==null && l.issued()==3);
                if (!alreadyClaimed) check(l.claim(PATH,primary,effective,h,3));
                check(l.discharge(PATH,primary,h,3,Disposition.RECOVERED));
                check(l.outstanding()==2 && !l.retire(PATH,primary));
                check(l.issueCleanup(PATH,primary,secondary)==null);
                finish(l,child,secondaryChannel,h);
                check(!l.retire(PATH,child) && !l.retire(PATH,primary));
                finish(l,nested,secondaryChannel,h);
                check(l.outstanding()==0 && !l.retire(PATH,child));
                check(l.retire(PATH,nested));
                // Free slot and unused sequence: only discharged-primary guard can reject.
                check(l.issueCleanup(PATH,primary,secondary)==null && l.issued()==3);
                check(l.issueCleanup(PATH,child,secondary)==null && l.issued()==3);
                check(l.retire(PATH,child) && l.retire(PATH,primary));
                var next=l.issue(PATH,original);
                check(next.slot()==primary.slot() && next.sequence()==4);
                check(l.issueCleanup(PATH,primary,secondary)==null);
                check(l.issueCleanup(PATH,next,secondary)==null);
                check(l.issued()==4 && l.outstanding()==1);
                check(l.origin(PATH,next).equals(original) && l.primary(PATH,next)==null);
                cases++;
            }
        }
        check(cases==2400);
        System.out.println("PASS 2400 primary/cleanup/nested occurrence cases; STRUCTURAL_ONLY");
    }
}
