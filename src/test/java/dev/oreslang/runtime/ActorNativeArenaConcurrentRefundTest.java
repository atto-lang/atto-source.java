package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Controlled monitor contention on actual host arena paths; no JNI allocation. */
@Timeout(30)
final class ActorNativeArenaConcurrentRefundTest {
    private static final class Call {
        final FutureTask<Void> result;
        final Thread thread;
        Call(Runnable action) {
            result = new FutureTask<>(action, null);
            thread = new Thread(result);
            thread.setDaemon(true);
            thread.start();
        }
        void done() throws Exception { result.get(8, TimeUnit.SECONDS); }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(8, TimeUnit.SECONDS), "controlled phase did not arrive");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void blocked(Call call) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (call.thread.getState() != Thread.State.BLOCKED
                && !call.result.isDone() && System.nanoTime() - deadline < 0) {
            Thread.sleep(1);
        }
        assertEquals(Thread.State.BLOCKED, call.thread.getState(),
                "contender must actually reach the arena monitor");
    }

    @Test
    void failedAdmissionSettlesBeforeOverlappingClose() throws Exception {
        var enteredProbe = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        var charged = new AtomicLong();
        var reserves = new AtomicInteger();
        var refundAttempts = new AtomicInteger();
        var refunds = new AtomicInteger();
        var admission = new IllegalStateException("injected admission");
        var refund = new IllegalStateException("retryable refund");
        var arena = new ActorNativeArena(256, () -> {}, bytes -> {
            charged.addAndGet(bytes);
            reserves.incrementAndGet();
            return () -> {
                if (refundAttempts.incrementAndGet() == 1) throw refund;
                charged.addAndGet(-bytes);
                refunds.incrementAndGet();
            };
        }, bytes -> {
            enteredProbe.countDown();
            await(releaseProbe);
            throw admission;
        });
        try {
            var allocate = new Call(() -> {
                assertSame(admission, assertThrows(IllegalStateException.class,
                        () -> arena.region(32)));
                assertArrayEquals(new Throwable[]{refund}, admission.getSuppressed());
            });
            await(enteredProbe);
            var close = new Call(arena::close);
            blocked(close);
            assertEquals(32, charged.get());
            assertEquals(1, reserves.get());
            assertEquals(0, refundAttempts.get());
            releaseProbe.countDown();
            allocate.done();
            close.done();
            assertEquals(0, charged.get());
            assertEquals(2, refundAttempts.get());
            assertEquals(1, refunds.get());
            assertThrows(IllegalStateException.class, () -> arena.region(1));
            arena.close();
            assertEquals(1, reserves.get());
            assertEquals(1, refunds.get());
        } finally {
            releaseProbe.countDown();
            arena.close();
        }
    }

    @Test
    void concurrentCloseAndAdmissionWaitForOneRefundAndNoNewReservation() throws Exception {
        var refundEntered = new CountDownLatch(1);
        var releaseRefund = new CountDownLatch(1);
        var charged = new AtomicLong();
        var reserves = new AtomicInteger();
        var attempts = new AtomicInteger();
        var refunds = new AtomicInteger();
        var probes = new AtomicInteger();
        var arena = new ActorNativeArena(256, () -> {}, bytes -> {
            charged.addAndGet(bytes);
            reserves.incrementAndGet();
            return () -> {
                if (attempts.incrementAndGet() == 1)
                    throw new IllegalStateException("retryable refund");
                refundEntered.countDown();
                await(releaseRefund);
                charged.addAndGet(-bytes);
                refunds.incrementAndGet();
            };
        }, bytes -> {
            probes.incrementAndGet();
            throw new IllegalArgumentException("injected admission");
        });
        try {
            assertThrows(IllegalArgumentException.class, () -> arena.region(64));
            var firstClose = new Call(arena::close);
            await(refundEntered);
            var secondClose = new Call(arena::close);
            var admission = new Call(() ->
                    assertThrows(IllegalStateException.class, () -> arena.region(8)));
            blocked(secondClose);
            blocked(admission);
            assertEquals(64, charged.get());
            assertEquals(1, reserves.get());
            assertEquals(0, refunds.get());

            // A distinct arena must make progress even while this monitor is held.
            var otherCharge = new AtomicLong();
            var other = new Call(() -> {
                try (var sibling = new ActorNativeArena(256, () -> {}, bytes -> {
                    otherCharge.addAndGet(bytes);
                    return () -> otherCharge.addAndGet(-bytes);
                }, bytes -> { throw new IllegalArgumentException("sibling admission"); })) {
                    assertThrows(IllegalArgumentException.class, () -> sibling.region(16));
                }
            });
            other.done();
            assertEquals(0, otherCharge.get());
            assertEquals(64, charged.get());
            releaseRefund.countDown();
            firstClose.done();
            secondClose.done();
            admission.done();
            assertEquals(0, charged.get());
            assertEquals(1, reserves.get());
            assertEquals(1, probes.get());
            assertEquals(2, attempts.get());
            assertEquals(1, refunds.get());
        } finally {
            releaseRefund.countDown();
            arena.close();
        }
    }
}
