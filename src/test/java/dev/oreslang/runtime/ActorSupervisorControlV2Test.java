package dev.oreslang.runtime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ActorSupervisorControlV2Test {
    private static ActorRuntime.ActorFailureNotice notice(
            ActorRuntime.ActorId child,
            long generation,
            long sequence) {
        return new ActorRuntime.ActorFailureNotice(
                child,
                generation,
                Optional.empty(),
                ActorRuntime.ActorKind.SHARED,
                ActorRuntime.ActorFailureKind.FAILURE,
                sequence,
                IllegalStateException.class.getName());
    }

    @Test
    void laneIsBoundedGenerationFencedAndObservable() {
        var lane = new ActorSupervisorControlLane(1);
        var first = ActorRuntime.ActorId.create();
        var other = ActorRuntime.ActorId.create();

        lane.reserve(first, 7);
        assertThrows(IllegalStateException.class,
                () -> lane.publish(notice(first, 8, 1)));
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> lane.reserve(other, 1));

        assertTrue(lane.publish(notice(first, 7, 2)));
        assertFalse(lane.publish(notice(first, 7, 3)));

        var queued = lane.snapshot();
        assertEquals(1, queued.reserved());
        assertEquals(1, queued.pending());
        assertEquals(1, queued.published());
        assertEquals(1, queued.reservationRejected());
        assertEquals(1, queued.duplicatePublishRejected());

        var event = lane.poll().orElseThrow();
        assertEquals(2, event.notice().sequence());
        assertThrows(IllegalStateException.class, lane::poll);

        lane.retry(event);
        assertEquals(1, lane.snapshot().retried());
        var retry = lane.poll().orElseThrow();
        assertEquals(2, retry.notice().sequence());
        lane.ack(retry);

        var done = lane.snapshot();
        assertEquals(0, done.reserved());
        assertEquals(1, done.acknowledged());
    }

    @Test
    void failedTopLevelActorConsumesReservedRootSlotUntilObserved() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 1)) {
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> {
                        throw new IllegalStateException("boom");
                    });
            failed.send("fail");
            assertThrows(ExecutionException.class,
                    () -> failed.done().get(5, TimeUnit.SECONDS));

            var before = runtime.rootSupervisionStats();
            assertEquals(1, before.reserved());
            assertEquals(1, before.pending());
            assertEquals(1, before.published());

            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> runtime.spawnShared(
                            () -> (String message, ActorRuntime.ActorContext<String> context) -> { }),
                    "root CONTROL backpressure must prevent failure loss");

            // Polling does NOT release admission pressure. An unsettled lease
            // retains the reserved generation and close() retries by default.
            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                var event = lease.notice();
                assertEquals(failed.id(), event.actor());
                assertEquals(failed.generation(), event.generation());
                assertEquals(ActorRuntime.ActorFailureKind.FAILURE, event.failureKind());
                assertThrows(IllegalStateException.class,
                        runtime::pollRootSupervisionControl,
                        "only one root CONTROL delivery may be in flight");
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> runtime.spawnShared(
                                () -> (String message, ActorRuntime.ActorContext<String> context) -> { }),
                        "poll without ack must retain root backpressure");
                // Intentionally do not ack: close() must retry losslessly.
            }

            assertEquals(1, runtime.rootSupervisionStats().retried());
            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                assertEquals(failed.id(), lease.notice().actor());
                lease.ack();
            }
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());

            var next = runtime.<String>spawnShared(
                    () -> (message, context) -> { });
            next.stop();
            assertTrue(next.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void strictRootLeaseRetainsUncertainEffectAcrossCloseAndRejectsLegacyPoll() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 1)) {
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> { throw new IllegalStateException("boom"); });
            failed.send("fail");
            assertThrows(ExecutionException.class,
                    () -> failed.done().get(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlLease old;
            ActorRuntime.RootControlEffectAttempt effect;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                old = lease;
                assertFalse(lease.requiresReconciliation());
                effect = lease.beginEffect(ActorRuntime.RootControlEffectKind.STOP);
                assertTrue(lease.requiresReconciliation());
                assertThrows(IllegalStateException.class, lease::ack);
                assertThrows(IllegalStateException.class, () -> lease.beginEffect(ActorRuntime.RootControlEffectKind.STOP));
                // No outcome evidence: close only reoffers the observation.
            }
            assertEquals(1, runtime.rootSupervisionStats().reserved());
            assertThrows(IllegalStateException.class, runtime::pollRootSupervisionControl);
            try (var recovered = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertTrue(recovered.requiresReconciliation());
                assertEquals(old.notice(), recovered.notice());
                assertThrows(IllegalStateException.class, () -> old.confirmApplied(effect));
                assertThrows(IllegalStateException.class, recovered::ack);
                assertThrows(IllegalStateException.class, () -> recovered.beginEffect(ActorRuntime.RootControlEffectKind.RESTART));
                assertSame(effect, recovered.pendingEffect().orElseThrow());
                recovered.confirmApplied(effect); // test-owned authoritative outcome assertion
            }
            assertEquals(0, runtime.rootSupervisionStats().reserved());
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
        }
    }

    @Test
    void typedRootDecisionDoesNotExecuteOrSettleAnEffect() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 1)) {
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> { throw new IllegalStateException("boom"); });
            failed.send("fail");
            assertThrows(ExecutionException.class, () -> failed.done().get(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                // Policy computes a value; ledger reserves but never executes it.
                var decision = ActorRuntime.RootControlDecision.RESTART;
                var invocation = lease.submitDecision(decision).orElseThrow();
                assertEquals(ActorRuntime.RootControlEffectKind.RESTART, invocation.kind());
                assertSame(invocation, lease.pendingEffect().orElseThrow());
                assertEquals(1, runtime.rootSupervisionStats().reserved());
                assertThrows(IllegalStateException.class, () -> lease.submitDecision(
                        ActorRuntime.RootControlDecision.ACKNOWLEDGE));
                assertThrows(IllegalStateException.class, () -> lease.submitDecision(decision));
                lease.confirmFencedNotApplied(invocation); // test-owned evidence
            }
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertFalse(lease.requiresReconciliation());
                assertTrue(lease.submitDecision(ActorRuntime.RootControlDecision.ACKNOWLEDGE).isEmpty());
            }
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void retiredLeafStopRequiresPhysicalBarrierAndExactInvocation() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var other = runtime.<String>spawnShared(() -> (message, context) -> { });
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> { throw new IllegalStateException("boom"); });
            failed.done().whenCompleteRuntime((ignored, failure) -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("retirement test release timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            });
            ActorRuntime.RootControlEffectAttempt attempt;
            ActorRuntime.RootControlLease stale;
            try {
                failed.send("fail");
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                    stale = lease;
                    attempt = lease.submitDecision(ActorRuntime.RootControlDecision.STOP).orElseThrow();
                    assertThrows(IllegalStateException.class,
                            () -> lease.confirmRetiredLeafStop(attempt, failed));
                    assertThrows(IllegalArgumentException.class,
                            () -> lease.confirmRetiredLeafStop(attempt, other));
                    assertSame(attempt, lease.pendingEffect().orElseThrow());
                }
            } finally {
                release.countDown();
            }
            assertTrue(failed.awaitTermination(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertSame(attempt, lease.pendingEffect().orElseThrow());
                assertThrows(IllegalStateException.class,
                        () -> stale.confirmRetiredLeafStop(attempt, failed));
                var forged = new ActorRuntime.RootControlEffectAttempt(ActorRuntime.RootControlEffectKind.STOP);
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmRetiredLeafStop(forged, failed));
                lease.confirmRetiredLeafStop(attempt, failed);
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmRetiredLeafStop(attempt, failed));
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            other.stop();
        }
    }

    @Test
    void retiredLeafStopRejectsCleanupFailureEvenAfterBarrier() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 1)) {
            runtime.setActorExitHook(domain -> { throw new IllegalStateException("cleanup failure"); });
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> { throw new IllegalArgumentException("guest failure"); });
            failed.send("fail");
            assertTrue(failed.awaitTermination(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                var attempt = lease.submitDecision(ActorRuntime.RootControlDecision.STOP).orElseThrow();
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmRetiredLeafStop(attempt, failed));
                assertSame(attempt, lease.pendingEffect().orElseThrow());
                assertEquals(1, runtime.rootSupervisionStats().reserved());
            }
        }
    }

    @Test
    void subtreeStopWaitsForRemovedChildFinalBarrier() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var spawned = new CountDownLatch(1);
            var childDoneEntered = new CountDownLatch(1);
            var releaseChildDone = new CountDownLatch(1);
            var parent = runtime.<String>spawnShared(() -> (message, context) -> {
                if ("spawn".equals(message)) {
                    childRef.set(context.runtime().<String>spawnPrivate(
                            childContext -> (m, c) -> c.self().stop()));
                    spawned.countDown();
                } else {
                    throw new IllegalStateException("parent failure");
                }
            });
            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));
            var child = childRef.get();
            child.done().whenCompleteRuntime((ignored, failure) -> {
                childDoneEntered.countDown();
                try {
                    if (!releaseChildDone.await(10, TimeUnit.SECONDS))
                        throw new AssertionError("test release timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            });
            try {
                child.send("stop");
                assertTrue(childDoneEntered.await(5, TimeUnit.SECONDS));
                parent.send("fail");
                assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
                assertFalse(parent.awaitQualifiedSubtreeRetirement(0, TimeUnit.NANOSECONDS));
                try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                    assertEquals(parent.id(), lease.notice().actor());
                    var attempt = lease.submitDecision(ActorRuntime.RootControlDecision.STOP).orElseThrow();
                    assertThrows(IllegalStateException.class,
                            () -> lease.confirmRetiredSubtreeStop(attempt, parent));
                    assertSame(attempt, lease.pendingEffect().orElseThrow());
                }
            } finally {
                releaseChildDone.countDown();
            }
            assertTrue(parent.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                var attempt = lease.pendingEffect().orElseThrow();
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmRetiredLeafStop(attempt, parent));
                lease.confirmRetiredSubtreeStop(attempt, parent);
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
        }
    }

    @Test
    void subtreeStopRejectsPreviouslyRetiredUnqualifiedChild() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var exits = new AtomicInteger();
            runtime.setActorExitHook(domain -> {
                if (exits.getAndIncrement() == 0)
                    throw new IllegalStateException("child cleanup failed");
            });
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var spawned = new CountDownLatch(1);
            var observed = new CountDownLatch(1);
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.Behavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    if ("spawn".equals(message)) {
                        childRef.set(context.runtime().<String>spawnPrivate(
                                childContext -> (m, c) -> { throw new IllegalArgumentException("child"); }));
                        spawned.countDown();
                    } else {
                        throw new IllegalStateException("parent");
                    }
                }
                @Override public void onChildFailure(ActorRuntime.ActorFailureNotice notice,
                        ActorRuntime.ActorContext<String> context) {
                    observed.countDown();
                }
            });
            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));
            childRef.get().send("fail");
            assertTrue(childRef.get().awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(observed.await(5, TimeUnit.SECONDS));
            parent.send("fail");
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            assertFalse(parent.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(parent.id(), lease.notice().actor());
                var attempt = lease.submitDecision(ActorRuntime.RootControlDecision.STOP).orElseThrow();
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmRetiredSubtreeStop(attempt, parent));
                assertSame(attempt, lease.pendingEffect().orElseThrow());
            }
        }
    }

    @Test
    void managedRootRestartRetainsExactReplacementAcrossRetry() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 3)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt attempt;
            ActorRuntime.ActorRef<String> replacement;
            ActorRuntime.RootControlLease stale;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                stale = lease;
                attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                replacement = lease.startManagedRootRestart(attempt, original, c -> (m, ctx) -> { });
                assertNotEquals(original.id(), replacement.id());
                assertTrue(replacement.generation() > original.generation());
                assertThrows(IllegalStateException.class, () -> lease.confirmApplied(attempt));
                assertThrows(IllegalStateException.class, () -> lease.confirmFencedNotApplied(attempt));
                assertThrows(IllegalStateException.class,
                        () -> lease.startManagedRootRestart(attempt, original, c -> (m, ctx) -> { }));
            }
            replacement.ready().get(5, TimeUnit.SECONDS);
            var other = runtime.<String>spawnShared(() -> (m, c) -> { });
            other.ready().get(5, TimeUnit.SECONDS);
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertSame(attempt, lease.pendingEffect().orElseThrow());
                assertSame(replacement, lease.managedRestartReplacement(attempt).orElseThrow());
                assertThrows(IllegalStateException.class,
                        () -> stale.confirmManagedRootRestart(attempt, replacement));
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmManagedRootRestart(attempt, other));
                lease.confirmManagedRootRestart(attempt, replacement);
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            replacement.stop();
            other.stop();
        }
    }

    @Test
    void managedRootRestartAdmissionFailureCannotAuthorizeReplay() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 1)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt stale;
            ActorRuntime.ActorFailureNotice notice;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                notice = lease.notice();
                stale = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> lease.startManagedRootRestart(stale, original, c -> (m, ctx) -> { }));
                assertTrue(lease.managedRestartReplacement(stale).isEmpty());
                assertThrows(IllegalStateException.class, () -> lease.confirmApplied(stale));
                assertThrows(IllegalStateException.class, () -> lease.confirmFencedNotApplied(stale));
                assertEquals(1, runtime.rootSupervisionStats().reserved());
                lease.abandonDeferredManagedRootRestart(stale);
            }
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertSame(notice, lease.notice());
                assertFalse(lease.requiresReconciliation());
                assertThrows(IllegalStateException.class,
                        () -> lease.startManagedRootRestart(stale, original, c -> (m, ctx) -> { }));
                lease.submitDecision(ActorRuntime.RootControlDecision.ACKNOWLEDGE);
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
        }
    }

    @Test
    void deferredManagedRestartCanProceedAfterCapacityReturns() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            var occupier = runtime.<String>spawnShared(() -> (m, c) -> { });
            occupier.ready().get(5, TimeUnit.SECONDS);
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt attempt;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> lease.startManagedRootRestart(attempt, original, c -> (m, ctx) -> { }));
            }
            occupier.stop();
            assertTrue(occupier.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertSame(attempt, lease.pendingEffect().orElseThrow());
                var replacement = lease.startManagedRootRestart(attempt, original, c -> (m, ctx) -> { });
                assertThrows(IllegalStateException.class,
                        () -> lease.abandonDeferredManagedRootRestart(attempt));
                replacement.ready().get(5, TimeUnit.SECONDS);
                lease.confirmManagedRootRestart(attempt, replacement);
                replacement.stop();
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
        }
    }

    @Test
    void managedRootRestartRejectsReplacementInitializationFailure() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.ActorRef<String> replacement;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                var attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                replacement = lease.startManagedRootRestart(attempt, original,
                        c -> { throw new IllegalStateException("startup failure"); });
                assertThrows(ExecutionException.class, () -> replacement.ready().get(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmManagedRootRestart(attempt, replacement));
                assertSame(replacement, lease.managedRestartReplacement(attempt).orElseThrow());
                assertThrows(IllegalStateException.class, () -> lease.confirmFencedNotApplied(attempt));
                assertTrue(replacement.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
                assertEquals(2, runtime.rootSupervisionStats().reserved());
                assertThrows(IllegalStateException.class,
                        () -> lease.confirmManagedRootRestartFailed(attempt, original));
                lease.confirmManagedRootRestartFailed(attempt, replacement);
                assertEquals(1, runtime.rootSupervisionStats().reserved());
            }
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(replacement.id(), lease.notice().actor());
                assertEquals(replacement.generation(), lease.notice().generation());
                assertFalse(lease.requiresReconciliation());
                lease.ack();
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
        }
    }

    @Test
    void managedRestartRejectedFactoryReoffersOriginalWithoutConstruction() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt rejected;
            var factoryCalls = new java.util.concurrent.atomic.AtomicInteger();
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                rejected = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                assertThrows(SecurityException.class, () -> lease.startManagedRootRestart(rejected, original,
                        c -> { factoryCalls.incrementAndGet(); return (m, ctx) -> { }; }));
                assertEquals(0, factoryCalls.get());
                assertEquals(ManagedRestartConstructionFailure.FACTORY_REJECTED,
                        lease.managedRestartConstructionFailure(rejected).orElseThrow());
                assertTrue(lease.managedRestartReplacement(rejected).isEmpty());
                assertEquals(1, runtime.rootSupervisionStats().reserved());
                assertThrows(IllegalStateException.class, () -> lease.confirmFencedNotApplied(rejected));
                lease.retry();
            }
            try (var recovered = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertSame(rejected, recovered.pendingEffect().orElseThrow());
                recovered.confirmManagedRootRestartConstructionFailure(rejected);
            }
            try (var fresh = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(original.id(), fresh.notice().actor());
                assertFalse(fresh.requiresReconciliation());
                var next = fresh.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                assertNotSame(rejected, next);
                var replacement = fresh.startManagedRootRestart(next, original, c -> (m, ctx) -> { });
                replacement.ready().get(5, TimeUnit.SECONDS);
                fresh.confirmManagedRootRestart(next, replacement);
                replacement.stop();
            }
        }
    }

    @Test
    void managedRestartAfterShutdownSealHasPreconstructionReceipt() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            runtime.sealShutdownAdmission();
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                var attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                assertThrows(IllegalStateException.class,
                        () -> lease.startManagedRootRestart(attempt, original, c -> (m, ctx) -> { }));
                assertEquals(ManagedRestartConstructionFailure.RUNTIME_SEALED,
                        lease.managedRestartConstructionFailure(attempt).orElseThrow());
                assertTrue(lease.managedRestartReplacement(attempt).isEmpty());
                assertEquals(1, runtime.rootSupervisionStats().reserved());
                lease.confirmManagedRootRestartConstructionFailure(attempt);
            }
            try (var fresh = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(original.id(), fresh.notice().actor());
                assertFalse(fresh.requiresReconciliation());
                fresh.ack();
            }
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void managedRestartSuccessorPinnedUntilFailedHandoff() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 3)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            var unrelated = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("unrelated"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt attempt;
            ActorRuntime.ActorRef<String> replacement;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                replacement = lease.startManagedRootRestart(attempt, original,
                        c -> { throw new IllegalStateException("startup failure"); });
                assertThrows(ExecutionException.class,
                        () -> replacement.ready().get(5, TimeUnit.SECONDS));
                assertTrue(replacement.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
                unrelated.send("fail");
                assertTrue(unrelated.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
                lease.retry();
            }
            // Queue is successor, unrelated, predecessor. Preserve FIFO
            // among eligible notices without dropping the pinned head.
            try (var independent = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(unrelated.id(), independent.notice().actor());
                independent.ack();
            }
            try (var old = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(original.id(), old.notice().actor());
                assertSame(attempt, old.pendingEffect().orElseThrow());
                assertEquals(2, runtime.rootSupervisionStats().reserved());
                old.confirmManagedRootRestartFailed(attempt, replacement);
            }
            try (var successor = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(replacement.id(), successor.notice().actor());
                assertFalse(successor.requiresReconciliation());
                successor.ack();
            }
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void readyManagedReplacementFailureRemainsPinnedUntilSuccessSettlement() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var original = runtime.<String>spawnShared(
                    () -> (m, c) -> { throw new IllegalStateException("old"); });
            original.send("fail");
            assertTrue(original.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
            ActorRuntime.RootControlEffectAttempt attempt;
            ActorRuntime.ActorRef<String> replacement;
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                attempt = lease.submitDecision(ActorRuntime.RootControlDecision.RESTART).orElseThrow();
                replacement = lease.startManagedRootRestart(attempt, original,
                        c -> (m, ctx) -> { throw new IllegalStateException("after readiness"); });
                replacement.ready().get(5, TimeUnit.SECONDS);
                replacement.send("fail");
                assertTrue(replacement.awaitQualifiedSubtreeRetirement(5, TimeUnit.SECONDS));
                lease.retry();
            }
            try (var old = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(original.id(), old.notice().actor());
                assertThrows(IllegalStateException.class,
                        () -> old.confirmManagedRootRestartFailed(attempt, replacement));
                old.confirmManagedRootRestart(attempt, replacement);
            }
            try (var successor = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(replacement.id(), successor.notice().actor());
                successor.ack();
            }
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void rootLeaseExplicitRetryPreservesNoticeIdentityAndSequence() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 2)) {
            var failed = runtime.<String>spawnShared(
                    () -> (message, context) -> {
                        throw new IllegalStateException("boom");
                    });
            failed.send("fail");
            assertThrows(ExecutionException.class,
                    () -> failed.done().get(5, TimeUnit.SECONDS));

            ActorRuntime.ActorFailureNotice first;
            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                first = lease.notice();
                lease.retry();
            }
            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                assertEquals(first, lease.notice(),
                        "retry must redeliver the exact immutable notice");
                assertEquals(first.sequence(), lease.notice().sequence());
                lease.ack();
            }

            var stats = runtime.rootSupervisionStats();
            assertEquals(1, stats.published());
            assertEquals(1, stats.retried());
            assertEquals(1, stats.acknowledged());
            assertEquals(0, stats.pending());
            assertEquals(0, stats.reserved());
        }
    }

    @Test
    void childFailureControlOutranksAlreadyQueuedUserMailWithoutBorrowingMailbox() throws Exception {
        IsolatePolicy base = IsolatePolicy.developer();
        IsolatePolicy oneMessage = new IsolatePolicy(
                base.capabilities(),
                base.maxHeapBytes(),
                1,
                base.maxWallTime(),
                base.adversarial());

        try (ActorRuntime runtime = new ActorRuntime()) {
            CountDownLatch spawned = new CountDownLatch(1);
            CountDownLatch releaseParent = new CountDownLatch(1);
            CountDownLatch controlSeen = new CountDownLatch(1);
            CountDownLatch userSeen = new CountDownLatch(1);
            AtomicReference<ActorRuntime.ActorRef<String>> childRef = new AtomicReference<>();
            List<String> order = new CopyOnWriteArrayList<>();

            var parent = runtime.<String>spawnShared(
                    oneMessage,
                    () -> new ActorRuntime.Behavior<String>() {
                        @Override
                        public void onMessage(
                                String message,
                                ActorRuntime.ActorContext<String> context) throws Exception {
                            if ("spawn".equals(message)) {
                                childRef.set(context.runtime().spawnPrivate(
                                        childContext -> (m, c) -> {
                                            throw new IllegalArgumentException("child");
                                        }));
                                spawned.countDown();
                                assertTrue(releaseParent.await(5, TimeUnit.SECONDS));
                            } else if ("ordinary".equals(message)) {
                                order.add("user");
                                userSeen.countDown();
                            }
                        }

                        @Override
                        public void onChildFailure(
                                ActorRuntime.ActorFailureNotice failure,
                                ActorRuntime.ActorContext<String> context) {
                            assertEquals(childRef.get().id(), failure.actor());
                            assertEquals(ActorRuntime.ActorFailureKind.FAILURE,
                                    failure.failureKind());
                            assertThrows(SecurityException.class,
                                    () -> childRef.get().failure(),
                                    "parent actors must not import raw child Throwable graphs");
                            assertEquals(
                                    failure,
                                    childRef.get().terminalFailureNotice().orElseThrow());
                            order.add("CONTROL");
                            controlSeen.countDown();
                        }
                    });

            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));

            // This fills the actor's configured one-message USER mailbox.
            parent.send("ordinary");
            assertThrows(ActorRuntime.ActorMailboxFullException.class,
                    () -> parent.send("overflow"));

            // CONTROL has its own pre-reserved transport and must still arrive.
            childRef.get().send("fail");
            assertThrows(ExecutionException.class,
                    () -> childRef.get().done().get(5, TimeUnit.SECONDS));

            var pressured = runtime.actorDiagnostics(parent);
            assertEquals(ActorRuntime.ActorLifecycleState.RUNNING, pressured.lifecycle());
            assertEquals(1, pressured.userMailboxCapacity());
            assertEquals(1, pressured.queuedUserMessages());
            assertEquals(0, pressured.queuedContinuations());
            assertEquals(1, pressured.supervisorControl().pending());
            assertEquals(2, pressured.nextUserMessageSequence());
            assertEquals(-1, pressured.lastProcessedUserMessageSequence());
            assertEquals(1, runtime.runtimeDiagnostics().activeActors());
            assertEquals(2, runtime.runtimeDiagnostics()
                    .rootSupervisorControl().reserved(),
                    "parent plus failed-child root fallback slots stay reserved");

            releaseParent.countDown();
            assertTrue(controlSeen.await(5, TimeUnit.SECONDS));
            assertTrue(userSeen.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("CONTROL", "user"), order);

            // Callback observation precedes scheduler completion accounting.
            parent.drain().get(5, TimeUnit.SECONDS);
            var stats = runtime.supervisionStatsFor(parent);
            assertEquals(1, stats.published());
            assertEquals(1, stats.acknowledged());
            assertEquals(0, stats.pending());

            var drained = runtime.actorDiagnostics(parent);
            assertEquals(0, drained.queuedUserMessages());
            assertEquals(0, drained.supervisorControl().pending());
            assertEquals(2, drained.nextUserMessageSequence());
            assertEquals(1, drained.lastProcessedUserMessageSequence());

            parent.stop();
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
        }
    }

    @Test
    void stopCannotPublishActiveParentCallbackToRootBeforeLocalReturn() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var spawned = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.Behavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    var child = context.runtime().<String>spawnShared(
                            childContext -> (m, c) -> { throw new IllegalStateException("child"); });
                    childRef.set(child);
                    spawned.countDown();
                    child.send("fail");
                }
                @Override public void onChildFailure(ActorRuntime.ActorFailureNotice failure,
                        ActorRuntime.ActorContext<String> context) throws Exception {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                }
            });
            try {
                parent.send("spawn");
                assertTrue(spawned.await(5, TimeUnit.SECONDS));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                // Host stop synchronously waits for finalization; the held callback
                // must retain its receipt through the explicit stop deadline.
                var blocked = assertThrows(IllegalStateException.class, parent::stop);
                assertTrue(blocked.getMessage().contains("did not finalize within the stop deadline"),
                        blocked::getMessage);
                assertEquals(ActorRuntime.ActorLifecycleState.STOPPING,
                        runtime.actorDiagnostics(parent).lifecycle());
                assertTrue(runtime.pollRootSupervisionControl().isEmpty(),
                        "running parent callback must retain its original receipt");
            } finally {
                release.countDown();
            }
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(runtime.pollRootSupervisionControl().isEmpty(),
                    "normal callback completion settles rather than replays");
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void stoppedParentThrowTransfersUnknownInvocationOnlyAfterCallbackExit() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.Behavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    var child = context.runtime().<String>spawnShared(
                            childContext -> (m, c) -> { throw new IllegalStateException("child"); });
                    childRef.set(child);
                    child.send("fail");
                }
                @Override public void onChildFailure(ActorRuntime.ActorFailureNotice failure,
                        ActorRuntime.ActorContext<String> context) throws Exception {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    throw new IllegalStateException("ambiguous policy");
                }
            });
            try {
                parent.send("spawn");
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var blocked = assertThrows(IllegalStateException.class, parent::stop);
                assertTrue(blocked.getMessage().contains("did not finalize within the stop deadline"),
                        blocked::getMessage);
                assertEquals(ActorRuntime.ActorLifecycleState.STOPPING,
                        runtime.actorDiagnostics(parent).lifecycle());
                assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty(),
                        "active callback must not be handed to root");
            } finally {
                release.countDown();
            }
            assertThrows(ExecutionException.class, () -> parent.done().get(5, TimeUnit.SECONDS));
            boolean sawChild = false;
            for (int i = 0; i < 2; i++) {
                try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                    if (lease.notice().actor().equals(childRef.get().id())) {
                        sawChild = true;
                        var invocation = lease.pendingEffect().orElseThrow();
                        assertEquals(ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN,
                                invocation.kind());
                        assertThrows(IllegalStateException.class, lease::ack);
                        assertThrows(IllegalStateException.class,
                                () -> lease.beginEffect(ActorRuntime.RootControlEffectKind.RESTART));
                        lease.confirmApplied(invocation); // simulated trusted outcome
                    } else {
                        assertEquals(parent.id(), lease.notice().actor());
                        assertFalse(lease.requiresReconciliation());
                        lease.ack();
                    }
                }
            }
            assertTrue(sawChild);
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void typedParentDecisionAcknowledgesWithoutInvokingLegacyCallback() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var decided = new CountDownLatch(1);
            var calls = new AtomicInteger();
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.DecisionBehavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    var child = context.runtime().<String>spawnShared(
                            childContext -> (m, c) -> { throw new IllegalStateException("child"); });
                    child.send("fail");
                }
                @Override public ActorRuntime.ParentControlDecision decideChildFailure(
                        ActorRuntime.ActorFailureNotice notice) {
                    calls.incrementAndGet();
                    decided.countDown();
                    return ActorRuntime.ParentControlDecision.ACKNOWLEDGE;
                }
            });
            parent.send("spawn");
            assertTrue(decided.await(5, TimeUnit.SECONDS));
            parent.stop();
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void typedParentEscalationRetainsTypedInvocationAtRoot() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.DecisionBehavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    var child = context.runtime().<String>spawnShared(
                            childContext -> (m, c) -> { throw new IllegalStateException("child"); });
                    childRef.set(child);
                    child.send("fail");
                }
                @Override public ActorRuntime.ParentControlDecision decideChildFailure(
                        ActorRuntime.ActorFailureNotice notice) {
                    return ActorRuntime.ParentControlDecision.ESCALATE;
                }
            });
            parent.send("spawn");
            assertThrows(ExecutionException.class, () -> parent.done().get(5, TimeUnit.SECONDS));
            boolean sawChild = false;
            for (int i = 0; i < 2; i++) {
                try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                    if (lease.notice().actor().equals(childRef.get().id())) {
                        sawChild = true;
                        var invocation = lease.pendingEffect().orElseThrow();
                        assertEquals(ActorRuntime.RootControlEffectKind.ESCALATE, invocation.kind());
                        assertThrows(IllegalStateException.class, lease::ack);
                        lease.confirmApplied(invocation); // test-owned evidence
                    } else {
                        assertEquals(parent.id(), lease.notice().actor());
                        lease.ack();
                    }
                }
            }
            assertTrue(sawChild);
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void parentStopWinningBeforeTypedDecisionReturnCannotAdmitEscalation() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var childRef = new AtomicReference<ActorRuntime.ActorRef<String>>();
            var parent = runtime.<String>spawnShared(() -> new ActorRuntime.DecisionBehavior<String>() {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
                    var child = context.runtime().<String>spawnShared(
                            childContext -> (m, c) -> { throw new IllegalStateException("child"); });
                    childRef.set(child);
                    child.send("fail");
                }
                @Override public ActorRuntime.ParentControlDecision decideChildFailure(
                        ActorRuntime.ActorFailureNotice notice) throws Exception {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return ActorRuntime.ParentControlDecision.ESCALATE;
                }
            });
            try {
                parent.send("spawn");
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                parent.stop();
                assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty());
            } finally {
                release.countDown();
            }
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            // A trusted host decision hook is not proven pure. Conservatively
            // retain the unknown disposition, never mint an ESCALATE attempt.
            try (var lease = runtime.pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(childRef.get().id(), lease.notice().actor());
                var invocation = lease.pendingEffect().orElseThrow();
                assertEquals(ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN, invocation.kind());
                lease.confirmApplied(invocation); // test-owned disposition
            }
            assertTrue(runtime.pollRootSupervisionControlStrict().isEmpty(),
                    "STOP won; no new parent failure may be minted by the decision");
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test
    void defaultChildFailurePolicyEscalatesWithoutRawChildThrowable() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            CountDownLatch spawned = new CountDownLatch(1);
            AtomicReference<ActorRuntime.ActorRef<String>> childRef = new AtomicReference<>();

            var parent = runtime.<String>spawnShared(
                    () -> (message, context) -> {
                        var child = context.runtime().<String>spawnShared(
                                childContext -> (m, c) -> {
                                    throw new IllegalStateException("secret child diagnostic");
                                });
                        childRef.set(child);
                        spawned.countDown();
                        child.send("fail");
                    });

            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class,
                    () -> childRef.get().done().get(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class,
                    () -> parent.done().get(5, TimeUnit.SECONDS));

            List<ActorRuntime.ActorFailureNotice> root = new ArrayList<>();
            for (int i = 0; i < 2; ++i) {
                try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                    root.add(lease.notice());
                    assertEquals(lease.notice().actor().equals(childRef.get().id()),
                            lease.requiresReconciliation(),
                            "only transferred in-flight child policy needs reconciliation");
                    lease.ack(); // observation settlement, not an effect receipt
                }
            }
            assertTrue(root.stream().anyMatch(n -> n.actor().equals(childRef.get().id())));
            assertTrue(root.stream().anyMatch(n -> n.actor().equals(parent.id())));
            assertTrue(root.stream().noneMatch(
                    n -> n.diagnosticType().contains("secret child diagnostic")));
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
        }
    }

    @Test
    void lifecycleObserversNeverExportRawTerminalThrowableGraphs() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            var actor = runtime.<String>spawnShared(
                    () -> (message, context) -> {
                        IllegalStateException secret =
                                new IllegalStateException(
                                        "secret-token=do-not-cross",
                                        new RuntimeException("secret-cause"));
                        secret.addSuppressed(
                                new RuntimeException("secret-suppressed"));
                        thrown.set(secret);
                        throw secret;
                    });

            var output = actor.outputs().next();
            actor.send("fail");

            ExecutionException doneFailure = assertThrows(
                    ExecutionException.class,
                    () -> actor.done().get(5, TimeUnit.SECONDS));
            var doneSnapshot = assertInstanceOf(
                    ActorRuntime.ActorFailureSnapshotException.class,
                    doneFailure.getCause());
            assertNull(doneSnapshot.getCause());
            assertEquals(0, doneSnapshot.getSuppressed().length);
            assertFalse(doneSnapshot.getMessage().contains("secret-token"));
            assertFalse(doneSnapshot.getMessage().contains("secret-cause"));
            assertEquals(
                    IllegalStateException.class.getName(),
                    doneSnapshot.notice().diagnosticType());

            ExecutionException outputFailure = assertThrows(
                    ExecutionException.class,
                    () -> output.get(5, TimeUnit.SECONDS));
            var outputSnapshot = assertInstanceOf(
                    ActorRuntime.ActorFailureSnapshotException.class,
                    outputFailure.getCause());
            assertEquals(doneSnapshot.notice(), outputSnapshot.notice());

            // Trusted host diagnostics still retain the original failure.
            assertSame(thrown.get(), actor.failure().orElseThrow());

            var terminated = assertThrows(
                    ActorRuntime.ActorTerminatedException.class,
                    () -> actor.send("late"));
            assertNull(terminated.getCause(),
                    "send-to-dead must not smuggle the raw actor cause");

            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                assertEquals(doneSnapshot.notice(), lease.notice());
                lease.ack();
            }
        }
    }

    @Test
    void startupFailureReadyFutureIsCauseFreeButHostDiagnosticRemainsRaw() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            var actor = runtime.<String>spawnShared(() -> {
                IllegalArgumentException secret =
                        new IllegalArgumentException("secret-constructor-detail");
                thrown.set(secret);
                throw secret;
            });

            ExecutionException readyFailure = assertThrows(
                    ExecutionException.class,
                    () -> actor.ready().get(5, TimeUnit.SECONDS));
            var snapshot = assertInstanceOf(
                    ActorRuntime.ActorFailureSnapshotException.class,
                    readyFailure.getCause());
            assertNull(snapshot.getCause());
            assertFalse(snapshot.getMessage().contains("secret-constructor-detail"));
            assertEquals(
                    IllegalArgumentException.class.getName(),
                    snapshot.notice().diagnosticType());
            assertSame(thrown.get(), actor.failure().orElseThrow());

            try (var lease = runtime.pollRootSupervisionControl().orElseThrow()) {
                assertEquals(snapshot.notice(), lease.notice());
                lease.ack();
            }
        }
    }

    @Test
    void failureStormGetsPriorityButCannotStarveHealthyMailForever() throws Exception {
        final int children = 70;
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(4, 8, 64, 256))) {
            CountDownLatch spawned = new CountDownLatch(1);
            CountDownLatch releaseParent = new CountDownLatch(1);
            CountDownLatch allControl = new CountDownLatch(children);
            CountDownLatch userSeen = new CountDownLatch(1);
            List<ActorRuntime.ActorRef<String>> childRefs =
                    new CopyOnWriteArrayList<>();
            List<String> order = new CopyOnWriteArrayList<>();

            var parent = runtime.<String>spawnShared(
                    () -> new ActorRuntime.Behavior<String>() {
                        @Override
                        public void onMessage(
                                String message,
                                ActorRuntime.ActorContext<String> context) throws Exception {
                            if ("spawn".equals(message)) {
                                for (int i = 0; i < children; ++i) {
                                    childRefs.add(context.runtime().spawnPrivate(
                                            childContext -> (m, c) -> {
                                                throw new IllegalStateException("child");
                                            }));
                                }
                                spawned.countDown();
                                assertTrue(releaseParent.await(10, TimeUnit.SECONDS));
                            } else if ("ordinary".equals(message)) {
                                order.add("U");
                                userSeen.countDown();
                            }
                        }

                        @Override
                        public void onChildFailure(
                                ActorRuntime.ActorFailureNotice failure,
                                ActorRuntime.ActorContext<String> context) {
                            order.add("C");
                            allControl.countDown();
                        }
                    });

            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));
            parent.send("ordinary");

            for (var child : childRefs) {
                child.send("fail");
                assertThrows(ExecutionException.class,
                        () -> child.done().get(5, TimeUnit.SECONDS));
            }

            releaseParent.countDown();
            assertTrue(userSeen.await(10, TimeUnit.SECONDS));
            assertTrue(allControl.await(10, TimeUnit.SECONDS));

            int userIndex = order.indexOf("U");
            assertEquals(64, userIndex,
                    "exactly one healthy turn must run after the bounded 64-CONTROL burst");
            assertEquals(children + 1, order.size());

            // Await actual settlement, not merely the last callback's latch.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            var stats = runtime.supervisionStatsFor(parent);
            while (stats.acknowledged() < children && System.nanoTime() - deadline < 0) {
                Thread.sleep(1);
                stats = runtime.supervisionStatsFor(parent);
            }
            assertEquals(children, stats.published());
            assertEquals(children, stats.acknowledged());
            assertEquals(0, stats.pending());
            assertEquals(1, stats.fairnessYields());

            parent.stop();
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
        }
    }

    @Test
    void cancellationNoticeIsClassifiedWithoutThrowableTransport() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            CountDownLatch spawned = new CountDownLatch(1);
            CountDownLatch cancellationSeen = new CountDownLatch(1);
            AtomicReference<ActorRuntime.ActorRef<String>> childRef = new AtomicReference<>();

            var parent = runtime.<String>spawnShared(
                    () -> new ActorRuntime.Behavior<String>() {
                        @Override
                        public void onMessage(
                                String message,
                                ActorRuntime.ActorContext<String> context) {
                            childRef.set(context.runtime().spawnShared(
                                    childContext -> (m, c) -> { }));
                            spawned.countDown();
                        }

                        @Override
                        public void onChildFailure(
                                ActorRuntime.ActorFailureNotice failure,
                                ActorRuntime.ActorContext<String> context) {
                            if (failure.failureKind()
                                    == ActorRuntime.ActorFailureKind.CANCELLED) {
                                cancellationSeen.countDown();
                            }
                        }
                    });

            parent.send("spawn");
            assertTrue(spawned.await(5, TimeUnit.SECONDS));
            assertTrue(childRef.get().cancel());
            assertThrows(ExecutionException.class,
                    () -> childRef.get().done().get(5, TimeUnit.SECONDS));
            assertTrue(cancellationSeen.await(5, TimeUnit.SECONDS));

            parent.stop();
            assertTrue(parent.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
