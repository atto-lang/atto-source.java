package dev.oreslang.compiler;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.function.IntConsumer;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;
public final class ProbeEmergencyAllocations {
    private static final String PATH = "a".repeat(64);
    private static final OutOfMemoryError FAILURE = new OutOfMemoryError("injected");
    private static final IntConsumer HOOK = stage -> { if (stage == 0) throw FAILURE; };
    private static void check(boolean ok) { if (!ok) throw new AssertionError("probe"); }
    public static void main(String[] args) {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        check(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        long id = Thread.currentThread().threadId();
        var snapshot = validate(PATH, List.of(new Type(0,List.of())), true);
        var origin = new Origin(Channel.THROW,snapshot.key(0),Payload.EXACT);
        long[] sums=new long[4]; long[] max=new long[4];
        for(int i=0;i<12000;i++) {
            var full = new NominalOccurrenceLedgerV1(snapshot, PATH, 1, 2);
            var primary = ((Accepted)full.tryIssue(PATH,origin)).token();
            long b=bean.getThreadAllocatedBytes(id);
            var result=full.admitCleanupOrContain(PATH,primary,origin);
            long cap=bean.getThreadAllocatedBytes(id)-b;
            check(result==Emergency.CONTAINED);
            b=bean.getThreadAllocatedBytes(id);
            result=full.admitOrContain(PATH,origin);
            long sealed=bean.getThreadAllocatedBytes(id)-b;
            check(result==Emergency.SEALED_OR_BUSY);
            var exhausted=new NominalOccurrenceLedgerV1(snapshot,PATH,2,1);
            primary=((Accepted)exhausted.tryIssue(PATH,origin)).token();
            b=bean.getThreadAllocatedBytes(id);
            result=exhausted.admitCleanupOrContain(PATH,primary,origin);
            long seq=bean.getThreadAllocatedBytes(id)-b;
            check(result==Emergency.CONTAINED);
            var injection=new NominalOccurrenceLedgerV1(snapshot,PATH,2,2);
            b=bean.getThreadAllocatedBytes(id);
            result=injection.guardedAdmission(PATH,null,origin,false,HOOK);
            long oom=bean.getThreadAllocatedBytes(id)-b;
            check(result==Emergency.CONTAINED);
            if(i>=2000) {long[] a={cap,seq,oom,sealed}; for(int j=0;j<4;j++){check(a[j]>=0);sums[j]+=a[j];max[j]=Math.max(max[j],a[j]);}}
        }
        String[] labels={"capacity","sequence","injected_oom_stage0","sealed"};
        for(int j=0;j<4;j++) {
            System.out.printf("%s n=10000 allocated_total=%d max=%d%n",labels[j],sums[j],max[j]);
            check(sums[j]==0 && max[j]==0);
        }
        System.out.println("PASS 40000 measured emergency invocations; zero allocated bytes");
    }
}
