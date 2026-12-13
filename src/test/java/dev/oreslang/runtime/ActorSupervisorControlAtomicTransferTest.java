package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Optional;
import org.junit.jupiter.api.Test;

final class ActorSupervisorControlAtomicTransferTest {
    private static ActorRuntime.ActorFailureNotice notice(ActorRuntime.ActorId id,
            long generation, long sequence) {
        return new ActorRuntime.ActorFailureNotice(id, generation, Optional.empty(),
                ActorRuntime.ActorKind.SHARED, ActorRuntime.ActorFailureKind.FAILURE,
                sequence, IllegalStateException.class.getName());
    }

    @Test
    void missingLaterReservationLeavesInFlightAndPendingUnchanged() {
        var source = new ActorSupervisorControlLane(3);
        var root = new ActorSupervisorControlLane(3);
        var first = ActorRuntime.ActorId.create();
        var second = ActorRuntime.ActorId.create();
        var third = ActorRuntime.ActorId.create();
        source.reserve(first, 1);
        source.reserve(second, 1);
        source.reserve(third, 1);
        root.reserve(first, 1);
        root.reserve(second, 1);
        source.publish(notice(first, 1, 1));
        source.publish(notice(second, 1, 2));
        source.publish(notice(third, 1, 3));
        assertEquals(first, source.poll().orElseThrow().notice().actor());

        var sourceBefore = source.snapshot();
        var rootBefore = root.snapshot();
        assertThrows(IllegalStateException.class, () -> source.transferPublishedTo(root));
        assertEquals(sourceBefore, source.snapshot());
        assertEquals(rootBefore, root.snapshot());
        assertTrue(root.poll().isEmpty());

        root.reserve(third, 1);
        source.transferPublishedTo(root);
        assertEquals(0, source.snapshot().reserved());
        assertEquals(3, source.snapshot().transferred());
        for (var id : new ActorRuntime.ActorId[]{first, second, third}) {
            var delivery = root.poll().orElseThrow();
            assertEquals(id, delivery.notice().actor());
            assertEquals(id.equals(first), delivery.requiresReconciliation());
            root.ack(delivery);
        }
        assertTrue(root.poll().isEmpty());
        assertEquals(0, root.snapshot().reserved());
    }

    @Test
    void uncertainTransferSurvivesRetryAndFurtherTransferWithoutChangingNotice() {
        var source = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var fallback = new ActorSupervisorControlLane(2);
        var child = ActorRuntime.ActorId.create();
        var sibling = ActorRuntime.ActorId.create();
        for (var lane : new ActorSupervisorControlLane[]{source, root, fallback}) {
            lane.reserve(child, 1);
            lane.reserve(sibling, 1);
        }
        var original = notice(child, 1, 11);
        source.publish(original);
        source.publish(notice(sibling, 1, 12));
        var stale = source.poll().orElseThrow();
        assertFalse(stale.requiresReconciliation());
        source.transferPublishedTo(root);
        assertThrows(IllegalStateException.class, () -> source.ack(stale));
        var uncertain = root.poll().orElseThrow();
        assertSame(original, uncertain.notice());
        assertTrue(uncertain.requiresReconciliation());
        root.retry(uncertain);
        assertThrows(IllegalStateException.class, () -> root.ack(uncertain));
        root.transferPublishedTo(fallback);
        var ordinary = fallback.poll().orElseThrow();
        assertEquals(sibling, ordinary.notice().actor());
        assertFalse(ordinary.requiresReconciliation());
        fallback.ack(ordinary);
        var retained = fallback.poll().orElseThrow();
        assertSame(original, retained.notice());
        assertTrue(retained.requiresReconciliation());
        fallback.ack(retained);
        assertEquals(0, fallback.snapshot().reserved());
    }

    @Test
    void strictRootRejectsReplayAndLegacyDowngradeUntilExplicitReconciliation() {
        var source = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var child = ActorRuntime.ActorId.create();
        var sibling = ActorRuntime.ActorId.create();
        for (var id : new ActorRuntime.ActorId[]{child, sibling}) {
            source.reserve(id, 1);
            root.reserve(id, 1);
        }
        var original = notice(child, 1, 21);
        source.publish(original);
        source.publish(notice(sibling, 1, 22));
        var oldParent = source.poll().orElseThrow();
        source.transferPublishedTo(root);
        var recovery = root.pollStrictMapped(d -> d).orElseThrow();
        assertSame(original, recovery.notice());
        assertTrue(root.requiresReconciliation(recovery));
        var unknown = root.pendingEffect(recovery).orElseThrow();
        assertEquals(ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN, unknown.kind());
        var before = root.snapshot();
        assertThrows(IllegalStateException.class, () -> root.ack(recovery));
        assertThrows(IllegalStateException.class, () -> root.beginEffect(recovery, ActorRuntime.RootControlEffectKind.STOP));
        assertThrows(IllegalStateException.class, () -> root.confirmApplied(oldParent, unknown));
        assertThrows(IllegalStateException.class, () -> root.transferPublishedTo(source));
        assertEquals(before, root.snapshot());
        root.retry(recovery);
        assertThrows(IllegalStateException.class, root::poll);
        var next = root.pollStrictMapped(d -> d).orElseThrow();
        assertEquals(sibling, next.notice().actor());
        assertThrows(IllegalStateException.class, () -> root.confirmApplied(next, unknown));
        root.ack(next);
        var again = root.pollStrictMapped(d -> d).orElseThrow();
        assertSame(original, again.notice());
        assertTrue(root.requiresReconciliation(again));
        assertThrows(IllegalStateException.class, () -> root.confirmFencedNotApplied(recovery, unknown));
        assertSame(unknown, root.pendingEffect(again).orElseThrow());
        root.confirmFencedNotApplied(again, unknown);
        var fresh = root.pollStrictMapped(d -> d).orElseThrow();
        assertFalse(root.requiresReconciliation(fresh));
        assertThrows(IllegalStateException.class, () -> root.confirmApplied(again, unknown));
        assertThrows(IllegalStateException.class, () -> root.beginEffect(fresh,
                ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN));
        var effect = root.beginEffect(fresh, ActorRuntime.RootControlEffectKind.RESTART);
        assertEquals(ActorRuntime.RootControlEffectKind.RESTART, effect.kind());
        assertNotSame(unknown, effect);
        assertThrows(IllegalStateException.class, () -> root.confirmApplied(fresh, unknown));
        assertThrows(IllegalStateException.class, () -> root.confirmApplied(fresh,
                new ActorRuntime.RootControlEffectAttempt(ActorRuntime.RootControlEffectKind.RESTART)));
        assertTrue(root.requiresReconciliation(fresh));
        assertThrows(IllegalStateException.class, () -> root.beginEffect(fresh, ActorRuntime.RootControlEffectKind.STOP));
        assertThrows(IllegalStateException.class, () -> root.ack(fresh));
        root.confirmApplied(fresh, effect);
        assertEquals(0, root.snapshot().reserved());
        assertThrows(IllegalStateException.class, root::poll);
        assertTrue(root.pollStrictMapped(d -> d).isEmpty());
    }

    @Test
    void strictSwitchRejectsActiveLegacyLeaseAndFactoryFailureIsAtomic() {
        var lane = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        lane.reserve(child, 1);
        lane.publish(notice(child, 1, 31));
        var legacy = lane.poll().orElseThrow();
        assertThrows(IllegalStateException.class, () -> lane.pollStrictMapped(d -> d));
        lane.retry(legacy);
        var before = lane.snapshot();
        assertThrows(IllegalArgumentException.class,
                () -> lane.pollStrictMapped(d -> { throw new IllegalArgumentException("factory"); }));
        assertEquals(before, lane.snapshot());
        lane.ack(lane.poll().orElseThrow());
        assertTrue(lane.pollStrictMapped(d -> d).isEmpty());
        assertThrows(IllegalStateException.class, lane::poll);
    }

    @Test
    void concurrentStrictEffectAdmissionOnlyOneWinner() throws Exception {
        var root = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            for (int i = 1; i <= 1000; i++) {
                root.reserve(child, 1);
                root.publish(notice(child, 1, i));
                var delivery = root.pollStrictMapped(d -> d).orElseThrow();
                var start = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.Callable<Boolean> contender = () -> {
                    start.await();
                    try {
                        root.beginEffect(delivery, ActorRuntime.RootControlEffectKind.ESCALATE);
                        return true;
                    } catch (IllegalStateException rejected) {
                        return false;
                    }
                };
                var first = pool.submit(contender);
                var second = pool.submit(contender);
                start.countDown();
                assertNotEquals(first.get(5, java.util.concurrent.TimeUnit.SECONDS),
                        second.get(5, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(root.requiresReconciliation(delivery));
                var effect = root.pendingEffect(delivery).orElseThrow();
                assertThrows(IllegalStateException.class, () -> root.ack(delivery));
                root.retry(delivery);
                var recovery = root.pollStrictMapped(d -> d).orElseThrow();
                assertTrue(root.requiresReconciliation(recovery));
                assertSame(effect, root.pendingEffect(recovery).orElseThrow());
                assertThrows(IllegalStateException.class, () -> root.confirmApplied(delivery, effect));
                root.confirmApplied(recovery, effect);
                assertEquals(0, root.snapshot().reserved());
            }
        }
    }

    @Test
    void queuedOnlyTransferRetainsActiveIdentityAndLaterHandoffIsAtomic() {
        var source = new ActorSupervisorControlLane(3);
        var root = new ActorSupervisorControlLane(3);
        var active = ActorRuntime.ActorId.create();
        var sibling = ActorRuntime.ActorId.create();
        var later = ActorRuntime.ActorId.create();
        for (var id : new ActorRuntime.ActorId[]{active, sibling, later}) {
            source.reserve(id, 1);
            root.reserve(id, 1);
        }
        var original = notice(active, 1, 41);
        source.publish(original);
        source.publish(notice(sibling, 1, 42));
        var held = source.poll().orElseThrow();
        source.transferPublishedTo(root, false);
        assertEquals(1, source.snapshot().inFlight());
        assertEquals(0, source.snapshot().pending());
        assertEquals(1, root.snapshot().pending());
        var queued = root.pollStrictMapped(d -> d).orElseThrow();
        assertEquals(sibling, queued.notice().actor());
        assertFalse(root.requiresReconciliation(queued));
        root.ack(queued);
        assertTrue(root.pollStrictMapped(d -> d).isEmpty());
        assertThrows(IllegalStateException.class, () -> root.ack(held));
        source.publish(notice(later, 1, 43));
        source.transferPublishedTo(root, true);
        assertEquals(0, source.snapshot().reserved());
        assertThrows(IllegalStateException.class, () -> source.ack(held));
        var recovery = root.pollStrictMapped(d -> d).orElseThrow();
        assertSame(original, recovery.notice());
        var invocation = root.pendingEffect(recovery).orElseThrow();
        assertEquals(ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN, invocation.kind());
        assertThrows(IllegalStateException.class, () -> root.ack(recovery));
        root.retry(recovery);
        var next = root.pollStrictMapped(d -> d).orElseThrow();
        assertEquals(later, next.notice().actor());
        root.ack(next);
        var again = root.pollStrictMapped(d -> d).orElseThrow();
        assertSame(invocation, root.pendingEffect(again).orElseThrow());
        root.confirmApplied(again, invocation);
        assertEquals(0, root.snapshot().reserved());
    }

    @Test
    void normalCallbackDispositionRetiresReservedRootSlotWithoutDuplicate() {
        var source = new ActorSupervisorControlLane(1);
        var root = new ActorSupervisorControlLane(1);
        var child = ActorRuntime.ActorId.create();
        source.reserve(child, 1);
        root.reserve(child, 1);
        source.publish(notice(child, 1, 44));
        var held = source.poll().orElseThrow();
        source.transferPublishedTo(root, false);
        assertTrue(root.poll().isEmpty());
        source.ack(held);
        root.retireGracefully(child, 1);
        source.transferPublishedTo(root, true);
        assertTrue(root.poll().isEmpty());
        assertEquals(0, root.snapshot().reserved());
    }

    @Test
    void duplicateLaterNoticeCannotPartiallyPublishEarlierNotice() {
        var source = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var first = ActorRuntime.ActorId.create();
        var second = ActorRuntime.ActorId.create();
        for (var id : new ActorRuntime.ActorId[]{first, second}) {
            source.reserve(id, 1);
            root.reserve(id, 1);
        }
        source.publish(notice(first, 1, 1));
        source.publish(notice(second, 1, 2));
        root.publish(notice(second, 1, 2));
        var sourceBefore = source.snapshot();
        var rootBefore = root.snapshot();
        assertThrows(IllegalStateException.class, () -> source.transferPublishedTo(root));
        assertEquals(sourceBefore, source.snapshot());
        assertEquals(rootBefore, root.snapshot());
        var delivery = root.poll().orElseThrow();
        assertEquals(second, delivery.notice().actor());
        root.ack(delivery);
        assertTrue(root.poll().isEmpty());
    }

    @Test
    void staleGenerationCannotPartiallyTransfer() {
        var source = new ActorSupervisorControlLane(2);
        var root = new ActorSupervisorControlLane(2);
        var first = ActorRuntime.ActorId.create();
        var second = ActorRuntime.ActorId.create();
        source.reserve(first, 1);
        source.reserve(second, 1);
        root.reserve(first, 1);
        root.reserve(second, 2);
        source.publish(notice(first, 1, 1));
        source.publish(notice(second, 1, 2));
        var sourceBefore = source.snapshot();
        var rootBefore = root.snapshot();
        assertThrows(IllegalStateException.class, () -> source.transferPublishedTo(root));
        assertEquals(sourceBefore, source.snapshot());
        assertEquals(rootBefore, root.snapshot());
        assertTrue(root.poll().isEmpty());
    }
}
