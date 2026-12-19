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

    @Test
    @Timeout(15)
    void terminalFutureCannotAuthorizeReclaimWhileSchedulerNotificationOwnsReceipt() throws Exception {
        CountDownLatch notificationEntered = new CountDownLatch(1);
        CountDownLatch notificationAllowed = new CountDownLatch(1);
        CountDownLatch stopQuiet = new CountDownLatch(1);
        AtomicInteger releases = new AtomicInteger();
        AtomicInteger notifications = new AtomicInteger();
        try (OresScheduler scheduler = new OresScheduler(1)) {
            OresFuture<Integer> result = scheduler.startWithWallDeadline(
                    resume -> OresScheduler.done(42),
                    releases::incrementAndGet,
                    TimeUnit.MINUTES.toNanos(1),
                    new IllegalStateException("unexpected wall deadline"),
                    () -> {
                        notifications.incrementAndGet();
                        notificationEntered.countDown();
                        try {
                            if (!notificationAllowed.await(5, TimeUnit.SECONDS))
                                throw new AssertionError("notification gate");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                    });
            try {
                assertTrue(notificationEntered.await(5, TimeUnit.SECONDS));
                assertTrue(result.isDone(), "terminal CAS precedes notification drain");
                assertEquals(1, releases.get(), "physical task release already happened");
                assertEquals(1, notifications.get());
                scheduler.sealActorStopAdmission(stopQuiet::countDown).run();
                assertFalse(scheduler.actorStopPhysicallyQuiescent());
                assertTrue(scheduler.hasIncompleteCleanup());
                assertEquals(1L, stopQuiet.getCount(), "STOP cannot announce quiescence yet");
            } finally {
                notificationAllowed.countDown();
            }
            assertTrue(stopQuiet.await(5, TimeUnit.SECONDS));
            assertEquals(42, result.get(5, TimeUnit.SECONDS));
            assertTrue(scheduler.actorStopPhysicallyQuiescent());
            assertFalse(scheduler.hasIncompleteCleanup());
            assertEquals(1, releases.get());
            assertEquals(1, notifications.get());
        }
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
                assertTrue(scheduler.hasIncompleteCleanup(),
                        "failed physical release must remain quarantined");
            } else {
                assertThrows(CancellationException.class, () -> result.get(5, TimeUnit.SECONDS));
            }
            assertTrue(notificationsDrained.await(5, TimeUnit.SECONDS));
            assertEquals(1, releaseCalls.get());
            assertEquals(1, notificationCalls.get());
            // Physical execution can stop even when reclamation is prohibited.
            // Wait for the scheduler's own terminal notification accounting,
            // not merely the user-observable completion Future.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!scheduler.actorStopPhysicallyQuiescent() && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertTrue(scheduler.actorStopPhysicallyQuiescent(),
                    "all physical execution and notification receipts must retire");
            assertEquals(failRelease, scheduler.hasIncompleteCleanup(),
                    "only clean retirement may authorize actor reclamation");
        }
    }
}
