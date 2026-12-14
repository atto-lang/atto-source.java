package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic host-component regression; no guest/compiler dependencies. */
public final class LocalityCarrierPoolTerminationProbe {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            for (;;) try {
                if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("latch timeout");
                return;
            } catch (InterruptedException ex) { interrupted = true; }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r); t.setDaemon(true); return t;
    }
    private static void join(Thread t) throws InterruptedException {
        t.join(10_000);
        require(!t.isAlive(), "stop caller did not finish");
    }
    private static void heldReceipt() throws Exception {
        CountDownLatch exited = new CountDownLatch(1), running = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1), discarding = new CountDownLatch(1);
        CountDownLatch releaseReceipt = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(), bodies = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<List<Runnable>> first = new AtomicReference<>(), second = new AtomicReference<>();
        ThreadFactory factory = r -> daemon(() -> { try { r.run(); } finally { exited.countDown(); } });
        LocalityCarrierPool pool = new LocalityCarrierPool(1, 8, factory, 0, 2);
        require(pool.prestartAll() == 1, "start");
        pool.execute(() -> { running.countDown(); await(releaseWorker); });
        await(running);
        LocalityCarrierPool.DiscardableTurn queued = new LocalityCarrierPool.DiscardableTurn() {
            @Override public void run() { bodies.incrementAndGet(); }
            @Override public void discard() { calls.incrementAndGet(); discarding.countDown(); await(releaseReceipt); }
        };
        pool.execute(queued);
        Thread t = daemon(() -> { try { first.set(pool.shutdownNow()); } catch (Throwable ex) { error.set(ex); } });
        Thread sibling = daemon(() -> { try { second.set(pool.shutdownNow()); } catch (Throwable ex) { error.set(ex); } });
        try {
            t.start(); await(discarding); releaseWorker.countDown(); await(exited);
            require(pool.liveCarriers() == 0, "carrier still live");
            sibling.start(); join(sibling);
            require(second.get() != null && second.get().isEmpty(), "sibling stole receipt");
            require(!pool.isTerminated(), "termination exposed while receipt callback in flight");
            require(!pool.awaitTermination(20, TimeUnit.MILLISECONDS), "awaitTermination exposed held receipt");
        } finally {
            releaseWorker.countDown(); releaseReceipt.countDown(); join(t);
            if (sibling.getState() != Thread.State.NEW) join(sibling);
        }
        require(error.get() == null, "stop caller failure: " + error.get());
        require(first.get() != null && first.get().size() == 1 && first.get().get(0) == queued, "receipt ownership");
        require(calls.get() == 1 && bodies.get() == 0, "receipt exactly once");
        require(pool.awaitTermination(5, TimeUnit.SECONDS) && pool.isTerminated(), "terminal receipt missing");
        require(pool.shutdownNow().isEmpty() && pool.isTerminated(), "termination regressed");
    }
    private static void otherPaths() throws Exception {
        LocalityCarrierPool never = new LocalityCarrierPool(2, 8, LocalityCarrierPoolTerminationProbe::daemon);
        never.shutdown(); require(never.awaitTermination(1, TimeUnit.SECONDS), "unstarted graceful shutdown");
        require(never.shutdownNow().isEmpty() && never.isTerminated(), "unstarted monotonicity");
        LocalityCarrierPool neverStop = new LocalityCarrierPool(2, 8, LocalityCarrierPoolTerminationProbe::daemon);
        require(neverStop.shutdownNow().isEmpty() && neverStop.awaitTermination(1, TimeUnit.SECONDS), "unstarted STOP");
        LocalityCarrierPool normal = new LocalityCarrierPool(1, 8, LocalityCarrierPoolTerminationProbe::daemon);
        normal.prestartAll(); AtomicInteger ran = new AtomicInteger(); normal.execute(ran::incrementAndGet);
        normal.shutdown(); require(normal.awaitTermination(5, TimeUnit.SECONDS) && ran.get() == 1, "graceful drain");
        AtomicInteger starts = new AtomicInteger();
        LocalityCarrierPool partial = new LocalityCarrierPool(2, 8, r -> {
            if (starts.incrementAndGet() == 2) throw new IllegalStateException("factory failure");
            return daemon(r);
        });
        boolean failed = false;
        try { partial.prestartAll(); } catch (IllegalStateException ex) { failed = "factory failure".equals(ex.getMessage()); }
        require(failed && partial.awaitTermination(5, TimeUnit.SECONDS), "partial startup rollback");
    }
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 32; i++) heldReceipt();
        otherPaths();
        System.out.println("JAVA_STOP_TERMINATION_PASS held_receipt_rounds=32 sibling_return=true monotone=true startup_graceful_cases=4");
    }
}
