package dev.oreslang.runtime;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct tests for the live runtime ledger; integration tests separately
 * exercise the parent dispatcher and root fallback.
 */
@Timeout(15)
final class ActorSupervisorControlLanePortTest {
    private static ActorRuntime.ActorFailureNotice notice(
            ActorRuntime.ActorId child, long generation, long sequence) {
        return new ActorRuntime.ActorFailureNotice(
                child, generation, Optional.empty(),
                ActorRuntime.ActorKind.SHARED,
                ActorRuntime.ActorFailureKind.FAILURE,
                sequence, "test.Failure");
    }

    @Test
    void missingSecondRootReservationRejectsWholeTransferWithoutPartialMove() {
        var parent = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var a = ActorRuntime.ActorId.create();
        var b = ActorRuntime.ActorId.create();
        parent.reserve(a, 7);
        parent.reserve(b, 8);
        root.reserve(a, 7);
        assertTrue(parent.publish(notice(a, 7, 1)));
        assertTrue(parent.publish(notice(b, 8, 2)));

        assertThrows(IllegalStateException.class,
                () -> parent.transferPublishedTo(root));
        assertEquals(2, parent.snapshot().pending(),
                "preflight must not partially migrate already-published failures");
        assertEquals(0, parent.snapshot().transferred());
        assertEquals(0, root.snapshot().pending());
        assertEquals(0, root.snapshot().published());

        root.reserve(b, 8);
        parent.transferPublishedTo(root);
        assertEquals(0, parent.snapshot().reserved());
        assertEquals(0, parent.snapshot().pending());
        assertEquals(2, parent.snapshot().transferred());
        assertEquals(2, root.snapshot().pending());

        var first = root.poll().orElseThrow();
        assertEquals(a, first.notice().actor());
        root.ack(first);
        var second = root.poll().orElseThrow();
        assertEquals(b, second.notice().actor());
        root.ack(second);
        assertEquals(0, root.snapshot().reserved());
        assertEquals(2, root.snapshot().acknowledged());
    }

    @Test
    void staleOrOccupiedRootReservationNeverConsumesParentNotice() {
        var parent = new ActorSupervisorControlLane(1);
        var root = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        parent.reserve(child, 41);
        root.reserve(child, 40);
        assertTrue(parent.publish(notice(child, 41, 1)));

        assertThrows(IllegalStateException.class,
                () -> parent.transferPublishedTo(root));
        assertEquals(1, parent.snapshot().pending());
        assertEquals(0, parent.snapshot().transferred());
        assertEquals(0, root.snapshot().published());
        root.retireGracefully(child, 40);

        root.reserve(child, 41);
        assertTrue(root.publish(notice(child, 41, 99)));
        assertThrows(IllegalStateException.class,
                () -> parent.transferPublishedTo(root));
        assertEquals(1, parent.snapshot().pending());
        assertEquals(0, parent.snapshot().transferred());
        assertEquals(1, root.snapshot().published());
    }

    @Test
    void transferredInFlightNoticeCannotBeDroppedByParentAck() {
        var parent = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var a = ActorRuntime.ActorId.create();
        var b = ActorRuntime.ActorId.create();
        parent.reserve(a, 1);
        parent.reserve(b, 1);
        root.reserve(a, 1);
        root.reserve(b, 1);
        assertTrue(parent.publish(notice(a, 1, 10)));
        assertTrue(parent.publish(notice(b, 1, 11)));
        var oldOwnerLease = parent.poll().orElseThrow();
        assertEquals(a, oldOwnerLease.notice().actor());

        parent.transferPublishedTo(root);
        assertEquals(0, parent.snapshot().reserved());
        assertEquals(0, parent.snapshot().inFlight());
        assertEquals(2, parent.snapshot().transferred());
        assertThrows(IllegalStateException.class, () -> parent.ack(oldOwnerLease));

        var rootFirst = root.poll().orElseThrow();
        assertEquals(a, rootFirst.notice().actor());
        root.retry(rootFirst);
        var rootSecond = root.poll().orElseThrow();
        assertEquals(b, rootSecond.notice().actor());
        root.ack(rootSecond);
        var rootRetry = root.poll().orElseThrow();
        assertEquals(a, rootRetry.notice().actor());
        root.ack(rootRetry);
        assertEquals(0, root.snapshot().reserved());
        assertEquals(2, root.snapshot().acknowledged());
    }

    @Test
    void opposingTransfersDoNotDeadlockAndRetainEveryNotice() throws Exception {
        var a = new ActorSupervisorControlLane(2);
        var b = new ActorSupervisorControlLane(2);
        var childA = ActorRuntime.ActorId.create();
        var childB = ActorRuntime.ActorId.create();
        // Pre-reserve both IDs in both lanes to make both transfers initially
        // eligible, then race the two opposing handovers.
        a.reserve(childA, 1);
        a.reserve(childB, 1);
        b.reserve(childA, 1);
        b.reserve(childB, 1);
        assertTrue(a.publish(notice(childA, 1, 1)));
        assertTrue(b.publish(notice(childB, 1, 2)));

        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        Runnable aToB = () -> {
            try {
                if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                a.transferPublishedTo(b);
            } catch (IllegalStateException expectedAfterCompetingTransfer) {
                // The other transfer may have moved the destination's prior
                // notice first; fail-closed preflight is allowed.
            } catch (Throwable failure) {
                unexpected.compareAndSet(null, failure);
            }
        };
        Runnable bToA = () -> {
            try {
                if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                b.transferPublishedTo(a);
            } catch (IllegalStateException expectedAfterCompetingTransfer) {
                // See the symmetric race explanation above.
            } catch (Throwable failure) {
                unexpected.compareAndSet(null, failure);
            }
        };
        Thread one = new Thread(aToB, "control-a-to-b");
        Thread two = new Thread(bToA, "control-b-to-a");
        // A lock-order regression must fail the test, not pin the JVM forever.
        one.setDaemon(true);
        two.setDaemon(true);
        one.start();
        two.start();
        go.countDown();
        one.join(5_000);
        two.join(5_000);
        assertFalse(one.isAlive(), "A -> B must not hang acquiring monitors");
        assertFalse(two.isAlive(), "B -> A must not hang acquiring monitors");
        assertNull(unexpected.get());
        assertEquals(2, a.snapshot().pending() + b.snapshot().pending(),
                "two immutable notices must remain exactly once");
    }
    @Test
    void staleAndForeignSettlementLeasesCannotAckANewerDelivery() {
        var parent = new ActorSupervisorControlLane(1);
        var root = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        parent.reserve(child, 17);
        root.reserve(child, 17);
        assertTrue(parent.publish(notice(child, 17, 1)));

        var first = parent.poll().orElseThrow();
        parent.retry(first);
        var second = parent.poll().orElseThrow();

        // A timed-out first callback must not be able to ACK the second
        // callback's valid retry, even though child+generation are identical.
        assertThrows(IllegalStateException.class, () -> parent.ack(first));
        assertThrows(IllegalStateException.class, () -> parent.retry(first));
        assertThrows(IllegalStateException.class, () -> root.ack(second));
        assertEquals(1, parent.snapshot().inFlight());
        assertEquals(0, parent.snapshot().acknowledged());

        parent.transferPublishedTo(root);
        assertThrows(IllegalStateException.class, () -> parent.ack(second));
        assertEquals(0, parent.snapshot().reserved());
        var rootDelivery = root.poll().orElseThrow();
        assertEquals(1, rootDelivery.notice().sequence());
        root.ack(rootDelivery);
        assertThrows(IllegalStateException.class, () -> root.ack(rootDelivery));
        assertEquals(0, root.snapshot().reserved());
        assertEquals(1, root.snapshot().acknowledged());
    }

    @Test
    void localDeliveryIdentityDoesNotDependOnAnExhaustibleCounter() {
        var lane = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        lane.reserve(child, 47);
        var original = notice(child, 47, 100);
        assertTrue(lane.publish(original));

        // Retain every prior receipt to exercise nonreuse even while JVM
        // allocation/collection may recycle unrelated objects.
        var retired = new java.util.ArrayList<ActorSupervisorControlLane.Delivery>();
        for (int i = 0; i < 1024; i++) {
            var current = lane.poll().orElseThrow();
            assertSame(original, current.notice());
            for (var previous : retired) {
                assertNotSame(previous, current);
            }
            if (!retired.isEmpty()) {
                var previous = retired.get(retired.size() - 1);
                assertThrows(IllegalStateException.class, () -> lane.ack(previous));
                assertThrows(IllegalStateException.class, () -> lane.retry(previous));
            }
            lane.retry(current);
            retired.add(current);
            assertEquals(1, lane.snapshot().pending());
            assertEquals(1, lane.snapshot().reserved());
        }

        var finalDelivery = lane.poll().orElseThrow();
        lane.ack(finalDelivery);
        assertEquals(0, lane.snapshot().reserved());

        // Even an identical key and notice in a fresh slot cannot resurrect
        // authority from the old slot. Runtime generation admission is separate.
        lane.reserve(child, 47);
        assertTrue(lane.publish(original));
        var replacement = lane.poll().orElseThrow();
        for (var previous : retired) {
            assertThrows(IllegalStateException.class, () -> lane.ack(previous));
            assertThrows(IllegalStateException.class, () -> lane.retry(previous));
        }
        assertThrows(IllegalStateException.class, () -> lane.ack(finalDelivery));
        assertEquals(1, lane.snapshot().inFlight());
        lane.ack(replacement);
        assertEquals(0, lane.snapshot().reserved());
        assertEquals(2, lane.snapshot().acknowledged());
    }

    @Test
    void strictInvocationIdentitySurvivesRetainedObservationReoffers() {
        var lane = new ActorSupervisorControlLane(1);
        var id = ActorRuntime.ActorId.create();
        var original = notice(id, 47, 100);
        lane.reserve(id, 47);
        lane.publish(original);
        var first = lane.pollStrictMapped(d -> d).orElseThrow();
        var invocation = lane.beginEffect(first, ActorRuntime.RootControlEffectKind.RESTART);
        lane.retry(first);
        var retired = new java.util.ArrayList<ActorSupervisorControlLane.Delivery>();
        retired.add(first);
        for (int i = 0; i < 1024; i++) {
            var current = lane.pollStrictMapped(d -> d).orElseThrow();
            assertSame(original, current.notice());
            assertSame(invocation, lane.pendingEffect(current).orElseThrow());
            for (var previous : retired) assertNotSame(previous, current);
            var previous = retired.getLast();
            assertThrows(IllegalStateException.class, () -> lane.ack(previous));
            assertThrows(IllegalStateException.class, () -> lane.retry(previous));
            assertThrows(IllegalStateException.class, () -> lane.confirmApplied(previous, invocation));
            assertThrows(IllegalStateException.class,
                    () -> lane.confirmFencedNotApplied(previous, invocation));
            lane.retry(current);
            retired.add(current);
            assertEquals(1, lane.snapshot().pending());
            assertEquals(1, lane.snapshot().reserved());
        }
        var last = lane.pollStrictMapped(d -> d).orElseThrow();
        lane.confirmFencedNotApplied(last, invocation);
        var fresh = lane.pollStrictMapped(d -> d).orElseThrow();
        assertFalse(lane.requiresReconciliation(fresh));
        var second = lane.beginEffect(fresh, ActorRuntime.RootControlEffectKind.RESTART);
        assertNotSame(invocation, second);
        assertThrows(IllegalStateException.class, () -> lane.confirmApplied(fresh, invocation));
        lane.confirmApplied(fresh, second);
        lane.reserve(id, 47);
        lane.publish(original);
        var replacement = lane.pollStrictMapped(d -> d).orElseThrow();
        var third = lane.beginEffect(replacement, ActorRuntime.RootControlEffectKind.STOP);
        for (var previous : retired) {
            assertThrows(IllegalStateException.class, () -> lane.ack(previous));
            assertThrows(IllegalStateException.class, () -> lane.retry(previous));
            assertThrows(IllegalStateException.class, () -> lane.confirmApplied(previous, third));
        }
        assertThrows(IllegalStateException.class, () -> lane.confirmApplied(replacement, second));
        lane.confirmApplied(replacement, third);
        assertEquals(0, lane.snapshot().reserved());
    }

    @Test
    void typedDecisionAdmissionIsStrictAndCannotResolvePriorInvocation() {
        var lane = new ActorSupervisorControlLane(1);
        var id = ActorRuntime.ActorId.create();
        lane.reserve(id, 1);
        var original = notice(id, 1, 1);
        lane.publish(original);
        var legacy = lane.poll().orElseThrow();
        var before = lane.snapshot();
        for (var decision : ActorRuntime.RootControlDecision.values()) {
            assertThrows(IllegalStateException.class, () -> lane.submitDecision(legacy, decision));
        }
        assertEquals(before, lane.snapshot());
        lane.retry(legacy);
        for (var decision : ActorRuntime.RootControlDecision.values()) {
            var current = lane.pollStrictMapped(d -> d).orElseThrow();
            assertThrows(NullPointerException.class, () -> lane.submitDecision(current, null));
            var result = lane.submitDecision(current, decision);
            if (decision == ActorRuntime.RootControlDecision.ACKNOWLEDGE) {
                assertTrue(result.isEmpty());
                assertEquals(0, lane.snapshot().reserved());
                lane.reserve(id, 1);
                lane.publish(original);
                continue;
            }
            var attempt = result.orElseThrow();
            assertEquals(decision.name(), attempt.kind().name());
            assertSame(attempt, lane.pendingEffect(current).orElseThrow());
            var uncertain = lane.snapshot();
            for (var other : ActorRuntime.RootControlDecision.values()) {
                assertThrows(IllegalStateException.class, () -> lane.submitDecision(current, other));
            }
            assertEquals(uncertain, lane.snapshot());
            lane.retry(current);
            var recovery = lane.pollStrictMapped(d -> d).orElseThrow();
            assertSame(attempt, lane.pendingEffect(recovery).orElseThrow());
            assertThrows(IllegalStateException.class,
                    () -> lane.submitDecision(recovery, ActorRuntime.RootControlDecision.ACKNOWLEDGE));
            lane.confirmFencedNotApplied(recovery, attempt);
            var fresh = lane.pollStrictMapped(d -> d).orElseThrow();
            assertFalse(lane.requiresReconciliation(fresh));
            assertThrows(IllegalStateException.class, () -> lane.confirmApplied(fresh, attempt));
            lane.retry(fresh);
        }
        lane.submitDecision(lane.pollStrictMapped(d -> d).orElseThrow(),
                ActorRuntime.RootControlDecision.ACKNOWLEDGE);
        assertEquals(0, lane.snapshot().reserved());
    }

    @Test
    void competingAckAndRestartDecisionsHaveExactlyOneWinner() throws Exception {
        var lane = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        var original = notice(child, 1, 1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 1000; i++) {
                lane.reserve(child, 1);
                lane.publish(original);
                var delivery = lane.pollStrictMapped(d -> d).orElseThrow();
                var start = new CountDownLatch(1);
                java.util.concurrent.Callable<Boolean> ack = () -> {
                    start.await();
                    try {
                        lane.submitDecision(delivery, ActorRuntime.RootControlDecision.ACKNOWLEDGE);
                        return true;
                    } catch (IllegalStateException rejected) { return false; }
                };
                java.util.concurrent.Callable<Boolean> restart = () -> {
                    start.await();
                    try {
                        lane.submitDecision(delivery, ActorRuntime.RootControlDecision.RESTART);
                        return true;
                    } catch (IllegalStateException rejected) { return false; }
                };
                var first = pool.submit(ack);
                var second = pool.submit(restart);
                start.countDown();
                boolean ackWon = first.get(5, TimeUnit.SECONDS);
                boolean restartWon = second.get(5, TimeUnit.SECONDS);
                assertNotEquals(ackWon, restartWon);
                if (restartWon) {
                    var invocation = lane.pendingEffect(delivery).orElseThrow();
                    assertEquals(ActorRuntime.RootControlEffectKind.RESTART, invocation.kind());
                    assertEquals(1, lane.snapshot().reserved());
                    assertThrows(IllegalStateException.class, () -> lane.submitDecision(
                            delivery, ActorRuntime.RootControlDecision.ACKNOWLEDGE));
                    lane.confirmApplied(delivery, invocation); // simulated trusted outcome
                }
                assertEquals(0, lane.snapshot().reserved());
                assertThrows(IllegalStateException.class, () -> lane.submitDecision(
                        delivery, ActorRuntime.RootControlDecision.STOP));
            }
        }
    }

    @Test
    void admittedParentEscalationTransfersExactTypedIdentityAndRejectsLegacySettlement() {
        var parent = new ActorSupervisorControlLane(1);
        var root = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        var original = notice(child, 1, 7);
        parent.reserve(child, 1);
        root.reserve(child, 1);
        parent.publish(original);
        var local = parent.poll().orElseThrow();
        parent.admitParentEscalation(local);
        var invocation = parent.pendingEffect(local).orElseThrow();
        assertEquals(ActorRuntime.RootControlEffectKind.ESCALATE, invocation.kind());
        assertThrows(IllegalStateException.class, () -> parent.admitParentEscalation(local));
        assertThrows(IllegalStateException.class, () -> parent.ack(local));
        assertThrows(IllegalStateException.class, () -> parent.retry(local));
        parent.transferPublishedTo(root, false);
        assertTrue(root.poll().isEmpty());
        assertEquals(1, parent.snapshot().inFlight());
        parent.transferPublishedTo(root, true);
        assertThrows(IllegalStateException.class, () -> parent.ack(local));
        var before = root.snapshot();
        assertThrows(IllegalStateException.class, root::poll);
        assertEquals(before, root.snapshot());
        var recovery = root.pollStrictMapped(d -> d).orElseThrow();
        assertSame(original, recovery.notice());
        assertSame(invocation, root.pendingEffect(recovery).orElseThrow());
        assertThrows(IllegalStateException.class, () -> root.ack(recovery));
        root.confirmApplied(recovery, invocation);
        assertEquals(0, root.snapshot().reserved());
    }

    @Test
    void failedReceiptConstructionPreservesPendingNotice() {
        var lane = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        lane.reserve(child, 1);
        assertTrue(lane.publish(notice(child, 1, 1)));
        var before = lane.snapshot();
        var leaked = new AtomicReference<ActorSupervisorControlLane.Delivery>();
        assertThrows(IllegalStateException.class, () -> lane.pollMapped(delivery -> {
            leaked.set(delivery);
            throw new IllegalStateException("receipt construction failed");
        }));
        assertEquals(before, lane.snapshot());
        var delivery = lane.poll().orElseThrow();
        assertThrows(IllegalStateException.class, () -> lane.ack(leaked.get()));
        assertThrows(IllegalStateException.class, () -> lane.retry(leaked.get()));
        assertEquals(child, delivery.notice().actor());
        lane.ack(delivery);
    }
}

