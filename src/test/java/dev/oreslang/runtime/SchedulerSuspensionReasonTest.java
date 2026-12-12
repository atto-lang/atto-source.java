package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.runtime.OresScheduler.SuspensionReason.*;

final class SchedulerSuspensionReasonTest {
    @Test void stableSemanticIds() {
        var reasons = OresScheduler.SuspensionReason.values();
        assertEquals(14, reasons.length);
        assertArrayEquals(new int[]{0,1,2,3,4,5,6,7,8,9,10,11,12,13},
                java.util.Arrays.stream(reasons).mapToInt(OresScheduler.SuspensionReason::id).toArray());
        assertEquals(8, BACKPRESSURE.id());
        assertEquals(13, UNKNOWN_WAIT.id());
    }

    @Test void classifyExistingStepsWithoutChangingFutureOrTimerState() {
        var pending = new OresFuture<Integer>();
        var ready = OresFuture.completed(42);
        assertEquals(NONE, OresScheduler.done(42).potentialSuspensionReason());
        assertEquals(FUTURE_WAIT, OresScheduler.await(pending).potentialSuspensionReason());
        assertFalse(pending.isDone());
        assertEquals(FUTURE_WAIT, OresScheduler.await(ready).potentialSuspensionReason());
        assertTrue(ready.isDone());
        assertEquals(COOPERATIVE_YIELD, OresScheduler.cooperate().potentialSuspensionReason());
        try (var timers = new OresTimers()) {
            assertEquals(TIMER_WAIT, new OresScheduler.Sleep<Integer>(timers, 0).potentialSuspensionReason());
        }
    }
    @Test void separateReadyPendingAndCooperativeAdmission() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var scheduler = OresScheduler.runtimeOwned("reason-counter-test", 1,
                queue::add, Runnable::run);
        var pending = new OresFuture<Integer>();
        try {
            var result = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.await(pending) : OresScheduler.done(42));
            queue.remove().run();
            assertEquals(1, scheduler.pendingWaitAttempts(FUTURE_WAIT));
            assertEquals(0, scheduler.readyWaitFastPaths(FUTURE_WAIT));
            assertFalse(result.isDone());
            assertEquals(1, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertEquals(0, scheduler.publishedAtLeaseRelease(FUTURE_WAIT));
            assertThrows(UnsupportedOperationException.class, () -> pending.complete(42),
                    "public completion must not acquire producer authority");
            assertFalse(pending.isDone());
            assertTrue(pending.completeFromRuntime(42));
            queue.remove().run();
            assertEquals(42, result.join());

            var ready = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.await(OresFuture.completed(7)) : OresScheduler.done(7));
            while (!queue.isEmpty()) queue.remove().run();
            assertEquals(7, ready.join());
            assertEquals(1, scheduler.pendingWaitAttempts(FUTURE_WAIT));
            assertEquals(1, scheduler.readyWaitFastPaths(FUTURE_WAIT));
            assertEquals(1, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertEquals(1, scheduler.publishedAtLeaseRelease(FUTURE_WAIT));

            var yielded = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.cooperate() : OresScheduler.done(9));
            while (!queue.isEmpty()) queue.remove().run();
            assertEquals(9, yielded.join());
            assertEquals(1, scheduler.admittedCooperativeYields());
            assertEquals(0, scheduler.pendingWaitAttempts(COOPERATIVE_YIELD));
            assertEquals(0, scheduler.pendingAtLeaseRelease(COOPERATIVE_YIELD));
            assertEquals(0, scheduler.publishedAtLeaseRelease(COOPERATIVE_YIELD));
        } finally {
            pending.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }

    @Test void pendingRegistrationCanCompleteBeforePhysicalTurnRelease() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var pending = new OresFuture<Integer>();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var guestResumes = new java.util.concurrent.atomic.AtomicInteger();
        var completedInsideTurn = new java.util.concurrent.atomic.AtomicBoolean();
        var queuedInsideTurn = new java.util.concurrent.atomic.AtomicInteger(-1);
        var scheduler = OresScheduler.runtimeOwned("early-wake-before-release", 1,
                queue::add, turn -> {
                    turn.run();
                    // The guest has returned its Await step and registered the
                    // waiter, but the TurnExecutor has not returned: the
                    // scheduler's afterCarrierTurn has not released its lease.
                    if (turns.incrementAndGet() == 1) {
                        completedInsideTurn.set(pending.completeFromRuntime(42));
                        queuedInsideTurn.set(queue.size());
                    }
                });
        try {
            var result = scheduler.<Integer>start(resume -> {
                if (resume.initial()) return OresScheduler.await(pending);
                guestResumes.incrementAndGet();
                return OresScheduler.done((Integer) resume.value());
            });
            queue.remove().run();
            assertTrue(completedInsideTurn.get());
            assertEquals(0, queuedInsideTurn.get(), "no dispatch while lease is held");
            assertEquals(1, scheduler.pendingWaitAttempts(FUTURE_WAIT));
            assertEquals(0, scheduler.readyWaitFastPaths(FUTURE_WAIT));
            assertEquals(0, guestResumes.get(), "producer must not resume guest inline");
            assertEquals(0, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertEquals(1, scheduler.publishedAtLeaseRelease(FUTURE_WAIT));
            assertFalse(result.isDone());
            assertEquals(1, queue.size(), "one continuation after lease release");
            queue.remove().run();
            assertTrue(result.isDone());
            assertEquals(42, result.join());
            assertEquals(1, guestResumes.get());
            assertEquals(2, turns.get());
            assertTrue(queue.isEmpty());
        } finally {
            pending.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }
    @Test void atomicReleasePublicationAuthority() throws Exception {
        SuspensionReleaseAuthorityHarness.verify();
    }

    @Test void cancellationBeforeReleaseSuppressesReadyContinuation() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var pending = new OresFuture<Integer>();
        var resultRef = new java.util.concurrent.atomic.AtomicReference<OresFuture<Integer>>();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var resumed = new java.util.concurrent.atomic.AtomicInteger();
        var published = new java.util.concurrent.atomic.AtomicBoolean();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var scheduler = OresScheduler.runtimeOwned("cancel-before-release", 1, queue::add, turn -> {
            turn.run();
            if (turns.incrementAndGet() == 1) {
                published.set(pending.completeFromRuntime(42));
                cancelled.set(resultRef.get().cancel(false));
            }
        });
        try {
            var result = scheduler.<Integer>start(resume -> {
                if (resume.initial()) return OresScheduler.await(pending);
                resumed.incrementAndGet();
                return OresScheduler.done((Integer) resume.value());
            });
            resultRef.set(result);
            queue.remove().run();
            assertTrue(published.get());
            assertTrue(cancelled.get());
            assertTrue(result.isCancelled());
            assertTrue(queue.isEmpty(), "revoked task cannot schedule a new guest turn");
            assertEquals(0, resumed.get());
            assertEquals(1, turns.get());
            assertEquals(0, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertEquals(0, scheduler.publishedAtLeaseRelease(FUTURE_WAIT));
        } finally {
            pending.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }

    @Test void cancellationAfterReleaseRejectsAlreadyQueuedResume() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var pending = new OresFuture<Integer>();
        var resumed = new java.util.concurrent.atomic.AtomicInteger();
        var scheduler = OresScheduler.runtimeOwned("cancel-after-release", 1, queue::add, Runnable::run);
        try {
            var result = scheduler.<Integer>start(resume -> {
                if (resume.initial()) return OresScheduler.await(pending);
                resumed.incrementAndGet();
                return OresScheduler.done((Integer) resume.value());
            });
            queue.remove().run();
            assertTrue(queue.isEmpty());
            assertTrue(pending.completeFromRuntime(42));
            assertEquals(1, queue.size());
            assertTrue(result.cancel(false));
            while (!queue.isEmpty()) queue.remove().run();
            assertTrue(result.isCancelled());
            assertEquals(0, resumed.get(), "stale queued dispatch must not resume a cancelled task");
        } finally {
            pending.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }

    @Test void epochRegistrationPreservesIdentityAcrossDeliveryAndDetach() throws Exception {
        var old = new OresFuture<Integer>();
        var next = new OresFuture<Integer>();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var seenOld = new java.util.concurrent.atomic.AtomicLong();
        var seenNext = new java.util.concurrent.atomic.AtomicLong();
        var oldValue = new java.util.concurrent.atomic.AtomicReference<Integer>();
        var nextValue = new java.util.concurrent.atomic.AtomicReference<Integer>();
        var producerError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        OresFuture.RuntimeEpochCallback<Integer> callback = (epoch, value, failure) -> {
            if (epoch == 11) {
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        producerError.set(new AssertionError("callback release timed out"));
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    producerError.set(e);
                    return;
                }
                oldValue.set(value);
                seenOld.set(epoch);
            } else {
                nextValue.set(value);
                seenNext.set(epoch);
            }
        };
        var registration = old.whenCompleteRuntimeCancellable(11, callback);
        Thread producer = new Thread(() -> {
            try {
                if (!old.completeFromRuntime(41)) producerError.set(new AssertionError("publication rejected"));
            } catch (Throwable t) {
                producerError.set(t);
            }
        });
        producer.start();
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(registration.detach(), "claimed callback may still finish");
            next.whenCompleteRuntimeCancellable(12, callback);
            assertTrue(next.completeFromRuntime(42));
            assertEquals(12, seenNext.get());
            assertEquals(42, nextValue.get());
            assertEquals(0, seenOld.get());
        } finally {
            release.countDown();
            producer.join(5000);
        }
        assertFalse(producer.isAlive());
        assertNull(producerError.get());
        assertEquals(11, seenOld.get(), "old callback retains its original epoch");
        assertEquals(41, oldValue.get());
    }

    @Test void epochRegistrationHandlesSettledFailureCancellationAndDetach() {
        var observed = new java.util.concurrent.atomic.AtomicLong();
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        OresFuture.RuntimeEpochCallback<Integer> callback = (epoch, value, error) -> {
            observed.set(epoch);
            failure.set(error);
            count.incrementAndGet();
        };
        var ready = new OresFuture<Integer>();
        assertTrue(ready.completeFromRuntime(7));
        ready.whenCompleteRuntimeCancellable(21, callback);
        assertEquals(21, observed.get());
        assertNull(failure.get());
        var failed = new OresFuture<Integer>();
        var cause = new IllegalStateException("test");
        failed.whenCompleteRuntimeCancellable(22, callback);
        assertTrue(failed.failFromRuntime(cause));
        assertEquals(22, observed.get());
        assertSame(cause, failure.get());
        var cancelled = new OresFuture<Integer>();
        cancelled.whenCompleteRuntimeCancellable(23, callback);
        assertTrue(cancelled.cancel(false));
        assertEquals(23, observed.get());
        assertTrue(failure.get() instanceof java.util.concurrent.CancellationException);
        var detached = new OresFuture<Integer>();
        assertTrue(detached.whenCompleteRuntimeCancellable(24, callback).detach());
        assertTrue(detached.completeFromRuntime(8));
        assertEquals(3, count.get());
        assertThrows(IllegalArgumentException.class, () -> ready.whenCompleteRuntimeCancellable(0, callback));
    }

    @Test void consecutiveWaitEpochsKeepSeparateReleaseAccounting() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var first = new OresFuture<Integer>();
        var second = new OresFuture<Integer>();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var scheduler = OresScheduler.runtimeOwned("consecutive-epochs", 1, queue::add, Runnable::run);
        try {
            var result = scheduler.<Integer>start(resume -> switch (turns.incrementAndGet()) {
                case 1 -> OresScheduler.await(first);
                case 2 -> OresScheduler.await(second);
                default -> OresScheduler.done((Integer) resume.value());
            });
            queue.remove().run();
            assertEquals(1, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertTrue(first.completeFromRuntime(41));
            queue.remove().run();
            assertEquals(2, scheduler.pendingAtLeaseRelease(FUTURE_WAIT));
            assertFalse(result.isDone());
            assertTrue(queue.isEmpty());
            assertTrue(second.completeFromRuntime(42));
            queue.remove().run();
            assertEquals(42, result.join());
            assertEquals(3, turns.get());
            assertEquals(0, scheduler.publishedAtLeaseRelease(FUTURE_WAIT));
            assertTrue(queue.isEmpty());
        } finally {
            first.cancel(false);
            second.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }

    @Test void claimedOldFailureCannotPublishIntoShieldedCleanupWait() throws Exception {
        var queue = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var old = new OresFuture<Integer>();
        var cleanup = new OresFuture<Integer>();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var producerError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var cancelResume = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var cleanupResume = new java.util.concurrent.atomic.AtomicReference<OresScheduler.Resume>();
        var scheduler = OresScheduler.runtimeOwned("stale-failure-cleanup", 1, queue::add, Runnable::run);
        OresScheduler.CleanupAwareTask<Integer> task = resume -> {
            return switch (turns.incrementAndGet()) {
                case 1 -> OresScheduler.await(old);
                case 2 -> {
                    cancelResume.set(resume.failure());
                    yield OresScheduler.await(cleanup);
                }
                default -> {
                    cleanupResume.set(resume);
                    yield OresScheduler.done(42);
                }
            };
        };
        // A producer callback has already claimed its registration, but has
        // not yet reached the scheduler's generation/publication gate.
        var blockedFailure = new java.util.concurrent.CompletionException(new IllegalStateException("old")) {
            @Override public Throwable getCause() {
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        producerError.set(new AssertionError("old failure release timed out"));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    producerError.set(e);
                }
                return super.getCause();
            }
        };
        Thread producer = new Thread(() -> {
            try {
                if (!old.failFromRuntime(blockedFailure))
                    producerError.set(new AssertionError("old failure publication rejected"));
            } catch (Throwable t) {
                producerError.set(t);
            }
        });
        producer.setDaemon(true);
        try {
            var result = scheduler.start(task);
            queue.remove().run();
            assertTrue(OresScheduler.hasAwaitDependency(result));
            producer.start();
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(result.cancel(false));
            assertFalse(result.isDone(), "cleanup must run before terminal cancellation");
            queue.remove().run();
            assertTrue(cancelResume.get() instanceof java.util.concurrent.CancellationException);
            assertEquals(2, turns.get());
            assertTrue(OresScheduler.hasAwaitDependency(result));
            assertTrue(queue.isEmpty());

            release.countDown();
            producer.join(5000);
            assertFalse(producer.isAlive());
            assertNull(producerError.get());
            assertTrue(queue.isEmpty(), "old callback must not enqueue cleanup");
            assertTrue(OresScheduler.hasAwaitDependency(result), "old callback must not remove newer dependency");
            assertFalse(result.isDone());

            assertTrue(cleanup.completeFromRuntime(42));
            queue.remove().run();
            assertEquals(3, turns.get());
            assertEquals(42, cleanupResume.get().value());
            assertNull(cleanupResume.get().failure());
            assertTrue(result.isCancelled());
            assertFalse(OresScheduler.hasAwaitDependency(result));
            assertTrue(queue.isEmpty());
        } finally {
            release.countDown();
            producer.join(5000);
            old.cancel(false);
            cleanup.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }
}
