package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;

/** Exercises the actual structural adapter and inherited nominal claim ledger.
 * Does not establish compiler-selected handler or runtime correspondence. */
public final class VerifyNominalOccurrenceLedger {
    private static final String PATH = "a".repeat(64), STALE = "b".repeat(64);
    private static void check(boolean value) {
        if (!value) throw new AssertionError("occurrence invariant");
    }
    public static void main(String[] args) {
        var snapshot = validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var origin = new Origin(Channel.THROW,snapshot.key(1),Payload.EXACT);
        var handler = snapshot.key(0);
        var l = new NominalOccurrenceLedgerV1(snapshot,PATH,2,10002);
        var foreign = new NominalOccurrenceLedgerV1(snapshot,PATH,2,1);
        var foreignToken = foreign.issue(PATH,origin);
        var anchor = l.issue(PATH,origin);
        check(anchor.sequence()==foreignToken.sequence() && anchor.slot()==foreignToken.slot());
        check(!l.trap(PATH,foreignToken) && l.state(PATH,foreignToken)==null);
        check(!l.retire(PATH,anchor) && l.outstanding()==1);
        NominalOccurrenceLedgerV1.Token old = null;
        for (int i=0; i<10000; i++) {
            var t = l.issue(PATH,origin);
            check(t.sequence()==i+2L && t.slot()!=anchor.slot());
            check(l.issue(PATH,origin)==null && l.issued()==i+2L);
            check(l.issue(STALE,origin)==null && l.outstanding()==2);
            check(!l.retire(PATH,t) && !l.trap(STALE,t));
            if (old != null) {
                check(old.slot()==t.slot() && old.sequence()!=t.sequence());
                check(l.state(PATH,old)==null && !l.trap(PATH,old));
                check(!l.claim(PATH,old,Channel.ERR,handler,3));
                check(!l.discharge(PATH,old,handler,3,Disposition.RECOVERED));
                check(!l.retire(PATH,old));
            }
            check(l.trap(PATH,t) && !l.trap(PATH,t) && l.outstanding()==2);
            check(l.effectiveChannel(PATH,t)==Channel.ERR);
            check(!l.claim(PATH,t,Channel.THROW,handler,3));
            check(l.claim(PATH,t,Channel.ERR,handler,3) && l.outstanding()==2);
            check(!l.retire(PATH,t));
            check(!l.discharge(PATH,t,handler,4,Disposition.RECOVERED));
            check(l.discharge(PATH,t,handler,3,Disposition.RECOVERED));
            check(l.outstanding()==1 && l.retire(PATH,t) && !l.retire(PATH,t));
            check(l.state(PATH,anchor)==State.PENDING);
            check(l.effectiveChannel(PATH,anchor)==Channel.THROW);
            old=t;
        }
        var last=l.issue(PATH,origin);
        check(last.sequence()==10002L && l.issued()==10002L);
        check(l.claim(PATH,last,Channel.THROW,handler,3));
        check(l.discharge(PATH,last,handler,3,Disposition.RECOVERED) && l.retire(PATH,last));
        check(l.issue(PATH,origin)==null && l.issued()==10002L && l.outstanding()==1);
        check(l.claim(PATH,anchor,Channel.THROW,handler,3));
        check(l.discharge(PATH,anchor,handler,3,Disposition.RECOVERED) && l.retire(PATH,anchor));
        check(l.outstanding()==0 && l.issue(PATH,origin)==null);
        check(foreign.outstanding()==1 && foreign.state(PATH,foreignToken)==State.PENDING);
        System.out.println("PASS 10000 repeated occurrence cycles; stale, foreign, exhaustion and sibling controls; STRUCTURAL_ONLY");
    }
}
