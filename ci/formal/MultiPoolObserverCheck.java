import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

public final class MultiPoolObserverCheck {
    static final int ROUNDS = 20000;
    static void require(boolean v) { if (!v) throw new AssertionError("ledger snapshot invariant"); }
    public static void main(String[] args) throws Exception {
        var l = new MultiPoolReservationLedgerV1(new long[]{-1L, 7, 9}, 1);
        var gate = new CyclicBarrier(2);
        var failure = new AtomicReference<Throwable>();
        Thread writer = new Thread(() -> {
            try {
                boolean[] chosen = {true, true, true}; long[] amounts = {-1L, 7, 9};
                for (int i=0; i<ROUNDS; i++) {
                    gate.await();
                    long t = l.reserve(chosen, amounts); require(t != 0);
                    require(l.acknowledge_reclaim(t));
                    gate.await();
                }
            } catch (Throwable e) { failure.set(e); gate.reset(); }
        });
        writer.start();
        long[] out = new long[3];
        for (int i=0; i<ROUNDS; i++) {
            gate.await();
            require(l.snapshot_into(out));
            require((out[0]==0 && out[1]==0 && out[2]==0) || (out[0]==-1L && out[1]==7 && out[2]==9));
            gate.await();
        }
        writer.join(); require(failure.get()==null);
        require(l.snapshot_into(out) && out[0]==0 && out[1]==0 && out[2]==0);
        System.out.println("MULTI_POOL_OBSERVER_PASS rounds=20000");
    }
}
