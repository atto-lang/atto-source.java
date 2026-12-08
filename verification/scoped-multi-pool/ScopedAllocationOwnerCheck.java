package dev.atto.runtime.memory;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

public final class ScopedAllocationOwnerCheck {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("owner or debt mismatch"); }
    private static void denied(Runnable r) {
        try { r.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("owner or debt mismatch");
    }
    private static void balance(MultiPoolReservationLedgerV1 l, long... expected) {
        long[] actual=new long[expected.length]; require(l.snapshot_into(actual)&&Arrays.equals(actual,expected));
    }
    public static void main(String[] args) throws Exception {
        for(int round=0;round<128;round++) {
            var l=new MultiPoolReservationLedgerV1(new long[]{8,8},2);
            long peer=l.reserve(new boolean[]{true,true},new long[]{2,2}); require(peer!=0);
            var s=MultiPoolScopedAllocationV1.try_open(l,new boolean[]{true,true},new long[]{6,6}); require(s!=null);
            s.write(0,0,(byte)42); s.write(1,5,(byte)17);
            AtomicReference<Throwable> failure=new AtomicReference<>();
            Thread other=new Thread(()->{try {
                denied(()->s.size(0)); denied(()->s.read(0,0)); denied(()->s.write(0,0,(byte)7)); denied(s::close);
                balance(l,8,8);
                require(l.reserve(new boolean[]{true,true},new long[]{1,1})==0);
                require(l.acknowledge_reclaim(peer)); balance(l,6,6);
                long next=l.reserve(new boolean[]{true,true},new long[]{2,2}); require(next!=0);
                balance(l,8,8); require(l.acknowledge_reclaim(next)); balance(l,6,6);
            }catch(Throwable t){failure.set(t);}});
            other.start(); other.join();
            try(s) { if(failure.get()!=null) throw new AssertionError("owner or debt mismatch",failure.get());
                require(s.read(0,0)==42&&s.read(1,5)==17); balance(l,6,6);
            }
            s.close(); balance(l,0,0);
            denied(()->s.size(0)); denied(()->s.read(0,0)); denied(()->s.write(0,0,(byte)7));
        }
        System.out.println("JAVA_FFM_OWNER_PASS rounds=128 foreign_denials=512");
    }
}
