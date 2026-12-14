package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;

public final class VerifyNominalEmergencyContainment {
    private static final String PATH = "a".repeat(64);
    private static final OutOfMemoryError INJECTED = new OutOfMemoryError("injected");
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("emergency containment invariant");
    }
    private static Token accepted(Admission result) {
        check(result instanceof Accepted);
        return ((Accepted)result).token();
    }
    private static void verifySealed(NominalOccurrenceLedgerV1 l, Origin origin,
                                     Token primary, EmergencyReason reason, long issued, int live) {
        check(l.sealed() && l.containedOrigin()==origin && l.containedPrimary()==primary);
        check(l.containmentReason()==reason && l.issued()==issued && l.outstanding()==live);
        check(l.admitOrContain(PATH,origin)==Emergency.SEALED_OR_BUSY);
        check(l.admitCleanupOrContain(PATH,primary,origin)==Emergency.SEALED_OR_BUSY);
        check(l.tryIssue(PATH,origin)==Emergency.SEALED_OR_BUSY);
        check(l.tryIssueCleanup(PATH,primary,origin)==Emergency.SEALED_OR_BUSY);
        check(!l.trap(PATH,primary) && !l.retire(PATH,primary));
        check(!l.claim(PATH,primary,origin.channel(),origin.payload(),3));
        check(!l.discharge(PATH,primary,origin.payload(),3,Disposition.RECOVERED));
        check(l.containedOrigin()==origin && l.containedPrimary()==primary);
        check(l.issued()==issued && l.outstanding()==live);
    }
    public static void main(String[] args) {
        var s=validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var original=new Origin(Channel.THROW,s.key(1),Payload.EXACT);
        var secondary=new Origin(Channel.ERR,s.key(0),Payload.EXACT);
        int cases=0;
        for(int stage=0;stage<6;stage++) for(boolean cleanup:new boolean[]{false,true})
        for(int round=0;round<100;round++) {
            var l=new NominalOccurrenceLedgerV1(s,PATH,2,4);
            var p=accepted(l.tryIssue(PATH,original));
            final int fail=stage;
            check(l.guardedAdmission(PATH,p,secondary,cleanup,i->{
                if(i==fail) {
                    check(l.tryIssue(PATH,original)==Emergency.SEALED_OR_BUSY);
                    check(!l.trap(PATH,p));
                    throw INJECTED;
                }
            })==Emergency.CONTAINED);
            verifySealed(l,secondary,cleanup?p:null,EmergencyReason.ALLOCATION_FAILURE,1,1);
            check(l.origin(PATH,p)==original && l.state(PATH,p)==State.PENDING);
            cases++;
        }
        var full=new NominalOccurrenceLedgerV1(s,PATH,1,2);
        var p=accepted(full.tryIssue(PATH,original));
        check(full.admitCleanupOrContain(PATH,p,secondary)==Emergency.CONTAINED);
        verifySealed(full,secondary,p,EmergencyReason.CAPACITY,1,1);
        var exhausted=new NominalOccurrenceLedgerV1(s,PATH,2,1);
        var e=accepted(exhausted.tryIssue(PATH,original));
        check(exhausted.admitCleanupOrContain(PATH,e,secondary)==Emergency.CONTAINED);
        verifySealed(exhausted,secondary,e,EmergencyReason.SEQUENCE_EXHAUSTED,1,1);
        var normal=new NominalOccurrenceLedgerV1(s,PATH,2,3);
        check(normal.admitOrContain("invalid",original) instanceof Unadmitted);
        check(!normal.sealed() && normal.containedOrigin()==null && normal.issued()==0);
        var n=accepted(normal.admitOrContain(PATH,original));
        check(!normal.sealed() && normal.containedOrigin()==null && normal.issued()==1);
        try {
            normal.guardedAdmission(PATH,n,secondary,true,i->{throw new IllegalStateException("test");});
            throw new AssertionError("exception swallowed");
        } catch(IllegalStateException expected) {
            check(!normal.sealed() && normal.containedOrigin()==null && normal.issued()==1);
        }
        var c=accepted(normal.admitCleanupOrContain(PATH,n,secondary));
        check(normal.primary(PATH,c)==n && normal.outstanding()==2 && !normal.sealed());
        check(cases==1200);
        System.out.println("PASS 1200 injected OOM cases; capacity, sequence, reentry and success controls; STRUCTURAL_ONLY");
    }
}
