import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Test-only boundary seeding; production ledger and synchronized transitions are unchanged. */
public final class PhysicalLedgerFinalGenerationV1 {
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("final generation invariant");
    }

    public static void main(String[] args) throws Exception {
        Field field = PhysicalReservationLedgerV1.class.getDeclaredField("generations");
        field.setAccessible(true);
        var pool = Executors.newFixedThreadPool(2);
        int rounds = 0;
        try {
            for (int round = 0; round < 128; round++) {
                var ledger = new PhysicalReservationLedgerV1(-1L, 2);
                var foreign = new PhysicalReservationLedgerV1(-1L, 2);
                long[] generations = (long[]) field.get(ledger);
                Arrays.fill(generations, -2L);
                Receipt first = ledger.reserve(Long.MIN_VALUE);
                Receipt second = ledger.reserve(Long.MAX_VALUE);
                require(first != null && second != null && ledger.used() == -1L);
                require(ledger.reserve(1) == null && !foreign.acknowledgeReclaim(first));
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return ledger.acknowledgeReclaim(first); });
                var b = pool.submit(() -> { start.await(); return ledger.acknowledgeReclaim(second); });
                start.countDown();
                require(a.get(10, TimeUnit.SECONDS) && b.get(10, TimeUnit.SECONDS));
                require(ledger.used() == 0 && foreign.used() == 0);
                require(generations[0] == -1L && generations[1] == -1L);
                require(ledger.reserve(1) == null);
                require(!ledger.acknowledgeReclaim(first) && !ledger.acknowledgeReclaim(second));
                rounds++;
            }
            for (int round = 0; round < 128; round++) {
                var ledger = new PhysicalReservationLedgerV1(-1L, 1);
                long[] generations = (long[]) field.get(ledger);
                generations[0] = -2L;
                Receipt receipt = ledger.reserve(-1L);
                require(receipt != null);
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return ledger.acknowledgeReclaim(receipt); });
                var b = pool.submit(() -> { start.await(); return ledger.acknowledgeReclaim(receipt); });
                start.countDown();
                require(a.get(10, TimeUnit.SECONDS) ^ b.get(10, TimeUnit.SECONDS));
                require(ledger.used() == 0 && generations[0] == -1L && ledger.reserve(1) == null);
                rounds++;
            }
        } finally {
            pool.shutdownNow();
        }
        require(rounds == 256);
        System.out.println("LEDGER_FINAL_GENERATION_PASS sibling_rounds=128 duplicate_rounds=128");
    }
}
