package dev.oreslang.runtime;

import java.util.concurrent.*;

/** Actual host arbiter, same-owner reuse and exhaustion; not compiled guest proof. */
public final class ActorReadWriteLoansReuseMain {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void denied(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected admission denial");
    }
    @SuppressWarnings("try") // Explicit STOP before lexical cleanup is the test.
    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int histories = 0;
        try {
            for (int round = 0; round < 256; round++) {
                for (int oldMode = 0; oldMode < 2; oldMode++) {
                    for (int newMode = 0; newMode < 2; newMode++) {
                        try (var gate = new ActorReadWriteLoans()) {
                            Object owner = new Object(), other = new Object();
                            var old = oldMode == 0 ? gate.tryRead(owner) : gate.tryWrite(owner);
                            old.close();
                            var current = newMode == 0 ? gate.tryRead(owner) : gate.tryWrite(owner);
                            require(current != null && current.epoch() == old.epoch() + 1, "fresh loan");
                            var barrier = new CyclicBarrier(2);
                            Future<?> stale = pool.submit(() -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                old.close();
                                require(!old.heldBy(owner), "old authority");
                                return null;
                            });
                            Future<?> contender = pool.submit(() -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                require(gate.tryWrite(other) == null, "stale release opened writer gate");
                                require(current.heldBy(owner) && !current.heldBy(other), "current identity");
                                return null;
                            });
                            stale.get(10, TimeUnit.SECONDS);
                            contender.get(10, TimeUnit.SECONDS);
                            require(gate.activeCount() == 1, "successor physically lost");
                            require(gate.readerCount() == (newMode == 0 ? 1 : 0), "reader conservation");
                            require(gate.hasWriter() == (newMode == 1), "writer conservation");
                            gate.close();
                            require(!current.heldBy(owner) && gate.activeCount() == 1, "STOP physical retention");
                            old.close();
                            require(gate.activeCount() == 1, "old ticket retired successor");
                            current.close();
                            require(gate.activeCount() == 0 && gate.readerCount() == 0 && !gate.hasWriter(), "drain");
                            histories++;
                        }
                    }
                }
            }
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "executor did not terminate");
        }
        try (var gate = new ActorReadWriteLoans()) {
            var epoch = ActorReadWriteLoans.class.getDeclaredField("nextEpoch");
            epoch.setAccessible(true);
            epoch.setLong(gate, Long.MAX_VALUE - 1); // Host-only boundary injection.
            Object owner = new Object();
            var last = gate.tryRead(owner);
            require(last.epoch() == Long.MAX_VALUE, "last epoch not issued");
            denied(() -> gate.tryRead(new Object()));
            require(gate.activeCount() == 1 && last.heldBy(owner), "exhaustion corrupted active loan");
            last.close();
            denied(() -> gate.tryWrite(owner));
            denied(() -> gate.tryRead(owner));
            require(gate.activeCount() == 0 && gate.readerCount() == 0 && !gate.hasWriter(), "exhaustion leaked state");
        }
        require(histories == 1024, "incomplete histories");
        System.out.println("ACTUAL_LOAN_REUSE_PASS HOST_ONLY histories=" + histories + " exhaustion=PASS");
    }
}
