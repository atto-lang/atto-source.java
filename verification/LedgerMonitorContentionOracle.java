import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Directed contention on the actual ledger monitor, not just simultaneous starts. */
public final class LedgerMonitorContentionOracle {
    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    private static void contend(PhysicalReservationLedgerV1 ledger, Runnable a, Runnable b,
                                Runnable c) throws Exception {
        var ready = new CountDownLatch(3);
        var failure = new AtomicReference<Throwable>();
        Thread[] threads = new Thread[3];
        Runnable[] actions = {a, b, c};
        synchronized (ledger) {
            for (int i = 0; i < threads.length; i++) {
                final Runnable action = actions[i];
                threads[i] = new Thread(() -> {
                    try {
                        ready.countDown();
                        action.run();
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
                threads[i].setDaemon(true);
                threads[i].start();
            }
            require(ready.await(5, TimeUnit.SECONDS), "workers did not start");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (;;) {
                boolean blocked = true;
                for (Thread t : threads) blocked &= t.getState() == Thread.State.BLOCKED;
                if (blocked) break;
                require(failure.get() == null, "worker failed before contention");
                require(System.nanoTime() - deadline < 0, "workers did not block on monitor");
                Thread.sleep(1);
            }
        }
        for (Thread t : threads) {
            t.join(5000);
            require(!t.isAlive(), "worker failed to finish");
        }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    public static void main(String[] args) throws Exception {
        long[] caps = {1L, 7L, Long.MAX_VALUE, Long.MIN_VALUE, -1L};
        int rounds = 0;
        for (long cap : caps) {
            for (int i = 0; i < 64; i++) {
                var ledger = new PhysicalReservationLedgerV1(cap, 2);
                var peer = new PhysicalReservationLedgerV1(cap, 1);
                Receipt outsider = peer.reserve(cap);
                require(outsider != null, "peer setup");
                var a = new AtomicReference<Receipt>();
                var b = new AtomicReference<Receipt>();
                var observed = new AtomicReference<Long>();
                contend(ledger, () -> a.set(ledger.reserve(cap)),
                        () -> b.set(ledger.reserve(cap)), () -> observed.set(ledger.used()));
                require((a.get() == null) != (b.get() == null), "single reservation winner");
                require(observed.get() == 0L || observed.get() == cap, "reserve read not linearizable");
                require(ledger.used() == cap, "reservation accounting");
                Receipt winner = a.get() == null ? b.get() : a.get();
                require(!ledger.acknowledgeReclaim(outsider), "foreign refund");
                var x = new AtomicReference<Boolean>();
                var y = new AtomicReference<Boolean>();
                observed.set(null);
                contend(ledger, () -> x.set(ledger.acknowledgeReclaim(winner)),
                        () -> y.set(ledger.acknowledgeReclaim(winner)), () -> observed.set(ledger.used()));
                require(x.get() != y.get(), "single refund winner");
                require(observed.get() == 0L || observed.get() == cap, "refund read not linearizable");
                require(ledger.used() == 0L && peer.used() == cap, "refund accounting");
                Receipt retry = ledger.reserve(cap);
                require(retry != null && retry != winner, "fresh receipt");
                require(!ledger.acknowledgeReclaim(winner) && ledger.used() == cap, "stale refund");
                require(ledger.acknowledgeReclaim(retry) && peer.acknowledgeReclaim(outsider), "cleanup");
                require(ledger.used() == 0L && peer.used() == 0L, "final accounting");
                rounds++;
            }
        }
        require(rounds == 320, "inventory");
        System.out.println("LEDGER_MONITOR_CONTENTION_PASS rounds=320 contended_groups=640 blocked_calls=1920 reserve_winners=320 refund_winners=320");
    }
}
