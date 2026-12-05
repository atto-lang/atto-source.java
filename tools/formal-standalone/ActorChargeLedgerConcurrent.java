package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Contended logical accounting; callback faults precede external effects. */
public final class ActorChargeLedgerConcurrent {
    private static final int WORKERS = 8, ROUNDS = 1000, LIMIT = 3;
    private static final RuntimeException FAULT = new RuntimeException("synthetic pre-effect fault");
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        ActorChargeLedger ledger = new ActorChargeLedger(LIMIT);
        ActorChargeLedger.Kind[] kinds = ActorChargeLedger.Kind.values();
        AtomicLong external = new AtomicLong();
        AtomicInteger admitted = new AtomicInteger(), rejected = new AtomicInteger(), faults = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(WORKERS + 1);
        ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
        try {
            Future<?>[] tasks = new Future<?>[WORKERS];
            for (int w = 0; w < WORKERS; w++) {
                final int worker = w;
                tasks[w] = pool.submit(() -> {
                    for (int round = 0; round < ROUNDS; round++) {
                        ActorChargeLedger.Kind kind = kinds[(worker + round) % kinds.length];
                        barrier.await(10, TimeUnit.SECONDS);
                        boolean held = false;
                        try {
                            ledger.reserve(kind, 1, n -> {
                                check(n == 1, "charge amount");
                                check(external.incrementAndGet() <= LIMIT, "external capacity");
                            });
                            held = true;
                            admitted.incrementAndGet();
                        } catch (IllegalStateException denied) {
                            rejected.incrementAndGet();
                        }
                        barrier.await(10, TimeUnit.SECONDS);
                        barrier.await(10, TimeUnit.SECONDS);
                        if (held) {
                            try {
                                ledger.release(kind, 1, n -> { throw FAULT; });
                                throw new AssertionError("fault swallowed");
                            } catch (RuntimeException failure) {
                                check(failure == FAULT, "failure identity");
                                faults.incrementAndGet();
                            }
                            ledger.release(kind, 1, n -> {
                                check(n == 1, "refund amount");
                                check(external.decrementAndGet() >= 0, "external underflow");
                            });
                        }
                        barrier.await(10, TimeUnit.SECONDS);
                        barrier.await(10, TimeUnit.SECONDS);
                    }
                    return null;
                });
            }
            for (int round = 0; round < ROUNDS; round++) {
                barrier.await(10, TimeUnit.SECONDS);
                barrier.await(10, TimeUnit.SECONDS);
                long sum = 0;
                for (var kind : kinds) sum += ledger.used(kind);
                check(sum == LIMIT && external.get() == LIMIT && ledger.remaining() == 0, "admission conservation");
                check(admitted.get() == (round + 1) * LIMIT, "admission count");
                barrier.await(10, TimeUnit.SECONDS);
                barrier.await(10, TimeUnit.SECONDS);
                for (var kind : kinds) check(ledger.used(kind) == 0, "kind drained");
                check(external.get() == 0 && ledger.remaining() == LIMIT, "refund conservation");
                barrier.await(10, TimeUnit.SECONDS);
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            check(admitted.get() == 3000 && rejected.get() == 5000 && faults.get() == 3000, "inventory");
            System.out.printf("ACTUAL_LEDGER_CONCURRENT_PASS rounds=%d admissions=%d rejections=%d fault_retries=%d refunds=%d%n", ROUNDS, admitted.get(), rejected.get(), faults.get(), admitted.get());
        } finally {
            pool.shutdownNow();
            check(pool.awaitTermination(15, TimeUnit.SECONDS), "workers did not exit");
        }
    }
}
