package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

// Host-only, controlled concurrent external release. Not a scheduler proof.
final class ResearchConcurrentReleaseReplayTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void await(CountDownLatch latch) {
        try {
            require(latch.await(10, TimeUnit.SECONDS), "timed out waiting for release gate");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static final class Release {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        final IllegalStateException failure = new IllegalStateException("test release failure");
        final boolean fails;
        final ActorContinuationLedger.Admission receipt;

        Release(ActorContinuationLedger ledger, boolean fails) {
            this.fails = fails;
            receipt = ledger.admit(ActorContinuationLedger.Lane.SOURCE_TASK, calls::incrementAndGet,
                    () -> {
                        attempts.incrementAndGet();
                        entered.countDown();
                        await(proceed);
                        if (fails) throw failure;
                    });
        }

        void finish(Future<?> task) throws Exception {
            proceed.countDown();
            try {
                task.get(10, TimeUnit.SECONDS);
                require(!fails, "failed release returned success");
            } catch (ExecutionException ex) {
                require(fails && ex.getCause() == failure, "incorrect release exception");
            }
            receipt.close();
            require(attempts.get() == 1 && calls.get() == 1, "duplicate callback or release");
        }
    }

    private static void check(ExecutorService workers, int mask, int first) throws Exception {
        var ledger = new ActorContinuationLedger(2);
        Release[] releases = {new Release(ledger, (mask & 1) != 0),
                new Release(ledger, (mask & 2) != 0)};
        Future<?>[] tasks = {workers.submit(releases[0].receipt), workers.submit(releases[1].receipt)};
        try {
            for (Release r : releases) await(r.entered);
            require(ledger.snapshot().queued() == 0 && ledger.snapshot().running() == 2,
                    "both external releases must retain credit");
            require(!ledger.hasReleaseFailure(), "release failure before completion");
            ledger.sealAll();
            for (Release r : releases) r.receipt.close();
            require(!ledger.retirementReady() && ledger.snapshot().running() == 2,
                    "seal or close refunded physical credit");
            releases[first].finish(tasks[first]);
            int failedFirst = releases[first].fails ? 1 : 0;
            require(ledger.snapshot().running() == 1 + failedFirst && !ledger.retirementReady(),
                    "first completion changed the peer credit");
            require(ledger.hasReleaseFailure() == (failedFirst != 0), "first quarantine state");
            releases[1 - first].finish(tasks[1 - first]);
            int failed = Integer.bitCount(mask);
            require(ledger.snapshot().queued() == 0 && ledger.snapshot().running() == failed,
                    "terminal credit accounting");
            require(ledger.hasReleaseFailure() == (failed != 0), "terminal quarantine state");
            require(ledger.retirementReady() == (failed == 0), "terminal retirement");
            boolean denied = false;
            try { ledger.admit(ActorContinuationLedger.Lane.SOURCE_TASK, () -> {}); }
            catch (IllegalStateException expected) { denied = true; }
            require(denied, "admission after final seal");
        } finally {
            for (Release r : releases) r.proceed.countDown();
        }
    }

    @Test
    void replay() throws Exception { main(new String[0]); }

    public static void main(String[] args) throws Exception {
        int histories = 0;
        try (var workers = Executors.newFixedThreadPool(2)) {
            for (int repeat = 0; repeat < 100; repeat++) {
                for (int mask = 0; mask < 4; mask++) {
                    for (int first = 0; first < 2; first++) {
                        check(workers, mask, first);
                        histories++;
                    }
                }
            }
        }
        require(histories == 800, "coverage");
        System.out.println("JAVA_CONCURRENT_RELEASE_PASS histories=800 releases=1600");
    }
}
