package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Actual host arbiter, bounded concurrent histories; not a guest or memory-model proof. */
public final class ActorReadWriteLoansConcurrentMain {
    private static final int ROUNDS = 128;
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void race(ExecutorService pool, Runnable a, Runnable b) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        Future<?> x = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); a.run(); return null; });
        Future<?> y = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); b.run(); return null; });
        x.get(10, TimeUnit.SECONDS);
        y.get(10, TimeUnit.SECONDS);
    }
    private static void empty(ActorReadWriteLoans gate) {
        require(gate.activeCount() == 0 && gate.readerCount() == 0 && !gate.hasWriter(),
                "physical cleanup conservation");
    }
    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int histories = 0;
        try {
            for (int round = 0; round < ROUNDS; round++) {
                try (var gate = new ActorReadWriteLoans()) {
                    Object reader = new Object(), writer = new Object();
                    var r = new AtomicReference<ActorReadWriteLoans.Ticket>();
                    var w = new AtomicReference<ActorReadWriteLoans.Ticket>();
                    race(pool, () -> r.set(gate.tryRead(reader)), () -> w.set(gate.tryWrite(writer)));
                    require((r.get() == null) != (w.get() == null), "read/write exclusion");
                    require(gate.activeCount() == 1, "exactly one admitted ticket");
                    require(gate.readerCount() == (r.get() == null ? 0 : 1), "reader count");
                    require(gate.hasWriter() == (w.get() != null), "writer count");
                    var winner = r.get() != null ? r.get() : w.get();
                    require(winner.epoch() == 1, "first epoch");
                    winner.close();
                    empty(gate);
                    histories++;
                }
                try (var gate = new ActorReadWriteLoans()) {
                    Object owner = new Object();
                    var a = new AtomicReference<ActorReadWriteLoans.Ticket>();
                    var b = new AtomicReference<ActorReadWriteLoans.Ticket>();
                    Runnable first = () -> { try { a.set(gate.tryRead(owner)); require(a.get() != null, "unexpected contention result"); } catch (IllegalStateException expected) {} };
                    Runnable second = () -> { try { b.set(gate.tryRead(owner)); require(b.get() != null, "unexpected contention result"); } catch (IllegalStateException expected) {} };
                    race(pool, first, second);
                    require((a.get() == null) != (b.get() == null), "one loan per owner");
                    require(gate.activeCount() == 1 && gate.readerCount() == 1, "owner conservation");
                    var winner = a.get() != null ? a.get() : b.get();
                    race(pool, winner::close, winner::close);
                    empty(gate);
                    var next = gate.tryRead(owner);
                    require(next != null && next.epoch() == winner.epoch() + 1, "fresh epoch");
                    require(!winner.heldBy(owner) && next.heldBy(owner), "old ticket remains released");
                    next.close();
                    empty(gate);
                    histories++;
                }
                try (var gate = new ActorReadWriteLoans()) {
                    Object owner = new Object();
                    var ticket = new AtomicReference<ActorReadWriteLoans.Ticket>();
                    race(pool, gate::close, () -> {
                        try { ticket.set(gate.tryRead(owner)); require(ticket.get() != null, "unexpected contention result"); } catch (IllegalStateException expected) {}
                    });
                    require(gate.activeCount() == (ticket.get() == null ? 0 : 1), "STOP preserves physical tickets");
                    require(!gate.hasWriter(), "no writer");
                    if (ticket.get() != null) {
                        require(!ticket.get().heldBy(owner), "STOP revokes view");
                        race(pool, ticket.get()::close, ticket.get()::close);
                    }
                    empty(gate);
                    histories++;
                }
            }
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "executor did not terminate");
        }
        require(histories == 384, "incomplete concurrent histories");
        System.out.println("ACTUAL_LOAN_CONCURRENT_HISTORIES=" + histories + " ROUNDS=" + ROUNDS);
    }
}
