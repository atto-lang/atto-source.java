package dev.atto.runtime.memory;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

public final class MultiPoolScopedAllocationCheck {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("allocation mismatch"); }
    private static long[] used(MultiPoolReservationLedgerV1 ledger) {
        long[] result = new long[3]; require(ledger.snapshot_into(result)); return result;
    }
    private static void expect_closed(MemorySegment segment) {
        try { segment.get(ValueLayout.JAVA_BYTE, 0); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("segment survived close");
    }
    private static final class InjectedFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
    public static void main(String[] args) throws Exception {
        int cases=0, success=0, rollback=0, attempts=0;
        for (int mask=1; mask<8; mask++) for (int a=1; a<=3; a++)
        for (int b=1; b<=3; b++) for (int c=1; c<=3; c++) for (int failure=0; failure<=3; failure++) {
            var ledger = new MultiPoolReservationLedgerV1(new long[]{4,4,4},2);
            long peer=ledger.reserve(new boolean[]{true,true,true},new long[]{1,1,1}); require(peer!=0);
            boolean[] selected={(mask&1)!=0,(mask&2)!=0,(mask&4)!=0};
            long[] sizes={a,b,c}, full={1,1,1}; int count=0;
            for (int p=0;p<3;p++) if (selected[p]) { full[p]+=sizes[p]; count++; }
            int fail=failure; int[] seen={0}; MemorySegment[] escaped=new MemorySegment[3];
            boolean ok=fail==0||fail>count;
            try (var scope=MultiPoolScopedAllocationV1.open_checked(ledger,selected,sizes,p->{
                require(Arrays.equals(used(ledger),full));
                if (++seen[0]==fail) throw new InjectedFailure();
            })) {
                require(ok && scope!=null);
                for (int p=0;p<3;p++) {
                    MemorySegment s=scope.data(p); require((s!=null)==selected[p]); escaped[p]=s;
                    if (s!=null) { require(s.byteSize()==sizes[p]); s.set(ValueLayout.JAVA_BYTE,s.byteSize()-1,(byte)42); require(s.get(ValueLayout.JAVA_BYTE,s.byteSize()-1)==42); }
                }
                success++;
            } catch (InjectedFailure expected) { require(!ok); rollback++; }
            require(seen[0]==(ok?count:fail)); attempts+=seen[0];
            for (var s:escaped) if(s!=null) expect_closed(s);
            require(Arrays.equals(used(ledger),new long[]{1,1,1}));
            require(ledger.acknowledge_reclaim(peer)&&Arrays.equals(used(ledger),new long[3])); cases++;
        }
        var ledger=new MultiPoolReservationLedgerV1(new long[]{8,8,8},1);
        var s=MultiPoolScopedAllocationV1.open(ledger,new boolean[]{true,true,false},new long[]{8,1,0});
        require(s!=null); var escaped=s.data(0); var rejection=new AtomicReference<Throwable>();
        Thread other=new Thread(()->{try{s.close();}catch(Throwable t){rejection.set(t);}});
        other.start(); other.join(); require(rejection.get() instanceof IllegalStateException);
        require(Arrays.equals(used(ledger),new long[]{8,1,0}));
        require(MultiPoolScopedAllocationV1.open(ledger,new boolean[]{true,false,false},new long[]{0,0,0})==null);
        s.close(); s.close(); expect_closed(escaped); require(Arrays.equals(used(ledger),new long[3]));
        require(MultiPoolScopedAllocationV1.open(ledger,new boolean[]{true,false,false},new long[]{-1,0,0})==null);
        require(MultiPoolScopedAllocationV1.open(ledger,new boolean[3],new long[3])==null);
        try(var zero=MultiPoolScopedAllocationV1.open(ledger,new boolean[]{true,false,false},new long[3])) { require(zero!=null&&zero.data(0)==null); }
        require(Arrays.equals(used(ledger),new long[3]));
        require(cases==756&&success==432&&rollback==324&&attempts==1134);
        System.out.println("JAVA_FFM_SCOPED_PASS cases="+cases+" success="+success+" rollback="+rollback+" attempts="+attempts+" owner_fence=1");
    }
}
