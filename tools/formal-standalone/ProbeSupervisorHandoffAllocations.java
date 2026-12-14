package dev.oreslang.compiler;

import java.lang.management.ManagementFactory;
import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;

public final class ProbeSupervisorHandoffAllocations {
    private static final String PATH="a".repeat(64);
    private static void check(boolean ok) { if(!ok) throw new AssertionError("handoff allocation invariant"); }
    public static void main(String[] args) {
        var bean=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
        check(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        long id=Thread.currentThread().threadId();
        var s=validate(PATH,List.of(new Type(0,List.of())),true);
        var o=new Origin(Channel.THROW,s.key(0),Payload.EXACT);
        long offerBytes=0,claimBytes=0,rejectBytes=0;
        for(int i=0;i<12000;i++) {
            var l=new NominalOccurrenceLedgerV1(s,PATH,1,2);
            var h=l.supervisorHandoff();
            var p=((Accepted)l.tryIssue(PATH,o)).token();
            check(l.admitCleanupOrContain(PATH,p,o)==Emergency.CONTAINED);
            long b=bean.getThreadAllocatedBytes(id);
            boolean offered=l.offerToSupervisor(PATH);
            long a=bean.getThreadAllocatedBytes(id)-b;
            b=bean.getThreadAllocatedBytes(id);
            var claimed=h.claim();
            long c=bean.getThreadAllocatedBytes(id)-b;
            b=bean.getThreadAllocatedBytes(id);
            var rejected=h.claim();
            long r=bean.getThreadAllocatedBytes(id)-b;
            check(offered && claimed==l && rejected==null);
            if(i>=2000) {check(a==0 && c==0 && r==0); offerBytes+=a;claimBytes+=c;rejectBytes+=r;}
        }
        System.out.printf("PASS 30000 measured handoff operations; offer=%d claim=%d duplicate=%d bytes%n",offerBytes,claimBytes,rejectBytes);
    }
}
