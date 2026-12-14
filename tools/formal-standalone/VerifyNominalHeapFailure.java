package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;

/** JVM-generated heap failure at the test seam, not full-system OOM recovery. */
public final class VerifyNominalHeapFailure {
    private static final String PATH = "a".repeat(64);
    private static volatile byte[] sink;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("heap failure containment invariant");
    }
    public static void main(String[] args) {
        check(Runtime.getRuntime().maxMemory() <= 16L * 1024 * 1024);
        var s = validate(PATH,List.of(new Type(0,List.of()),new Type(1,List.of(0))),true);
        var original = new Origin(Channel.THROW,s.key(1),Payload.EXACT);
        var secondary = new Origin(Channel.ERR,s.key(0),Payload.EXACT);
        var l = new NominalOccurrenceLedgerV1(s,PATH,2,4);
        var p = ((Accepted)l.tryIssue(PATH,original)).token();
        var result = l.guardedAdmission(PATH,p,secondary,true,i->{
            if (i==4) sink = new byte[32 * 1024 * 1024];
        });
        check(result==Emergency.CONTAINED && sink==null);
        check(l.sealed() && l.containmentReason()==EmergencyReason.ALLOCATION_FAILURE);
        check(l.containedOrigin()==secondary && l.containedPrimary()==p);
        check(l.issued()==1 && l.outstanding()==1 && l.origin(PATH,p)==original);
        check(l.state(PATH,p)==State.PENDING);
        check(l.admitOrContain(PATH,original)==Emergency.SEALED_OR_BUSY);
        check(l.containedOrigin()==secondary && l.containedPrimary()==p);
        check(!l.trap(PATH,p) && !l.retire(PATH,p));
        System.out.println("PASS JVM heap allocation failure at prepublication seam; STRUCTURAL_ONLY");
    }
}
