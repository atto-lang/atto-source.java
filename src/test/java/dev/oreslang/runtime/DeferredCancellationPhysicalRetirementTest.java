package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class DeferredCancellationPhysicalRetirementTest {
    @Test
    @Timeout(15)
    void cancellationCannotPublishWhilePhysicalReleaseIsInFlight() throws Exception {
        exercise(false);
    }

    @Test
    @Timeout(15)
    void cancellationCannotConvertFailedPhysicalReleaseIntoCleanCancellation() throws Exception {
        exercise(true);
    }

    private static void exercise(boolean failRelease) throws Exception {
        CountDownLatch releaseEntered = new CountDownLatch(1);
        CountDownLatch releaseAllowed = new CountDownLatch(1);
        CountDownLatch notificationsDrained = new CountDownLatch(1);
        AtomicInteger releaseCalls = new AtomicInteger();
        AtomicInteger notificationCalls = new AtomicInteger();
        IllegalStateException injected = new IllegalStateException("injected physical release failure");
        try (OresScheduler scheduler = new OresScheduler(1)) {
            OresScheduler.CleanupAwareTask<Integer> task = resume -> OresScheduler.done(42);
            OresFuture<Integer> result = scheduler.start(task, () -> {
                releaseCalls.incrementAndGet();
                releaseEntered.countDown();
                try {
                    if (!releaseAllowed.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("physical release gate");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                if (failRelease) throw injected;
            });
            result.whenNotificationsDrainedRuntime(() -> {
                notificationCalls.incrementAndGet();
                notificationsDrained.countDown();
            });
            try {
                assertTrue(releaseEntered.await(5, TimeUnit.SECONDS));
                assertTrue(result.cancel(false), "deferred cancellation must be admitted");
                assertFalse(result.isDone(), "in-flight physical release is not a terminal receipt");
                assertFalse(result.isCancelled());
                assertEquals(0, notificationCalls.get());
                assertFalse(scheduler.actorStopPhysicallyQuiescent());
            } finally {
                releaseAllowed.countDown();
            }
            if (failRelease) {
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> result.get(5, TimeUnit.SECONDS));
                assertInstanceOf(OresScheduler.CleanupIncompleteError.class, failure.getCause());
                assertSame(injected, failure.getCause().getCause());
                assertFalse(result.isCancelled());
                assertFalse(scheduler.actorStopPhysicallyQuiescent(),
                        "failed physical release must remain quarantined");
            } else {
                assertThrows(CancellationException.class, () -> result.get(5, TimeUnit.SECONDS));
            }
            assertTrue(notificationsDrained.await(5, TimeUnit.SECONDS));
            assertEquals(1, releaseCalls.get());
            assertEquals(1, notificationCalls.get());
        }
    }
}
