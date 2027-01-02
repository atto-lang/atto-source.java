package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.oreslang.runtime.ActorRuntime.DataHealth.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
final class ActorDataHealthTest {
    private static IsolatePolicy oneSlot() {
        var base = IsolatePolicy.developer();
        return new IsolatePolicy(base.capabilities(), base.maxHeapBytes(), 1,
                base.maxWallTime(), base.adversarial());
    }

    @Test void healthLossRejectsTheWaiterAndPreservesTheAlreadyAdmittedMessage() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delivered = new CopyOnWriteArrayList<Integer>();
        try (var runtime = new ActorRuntime()) {
            var ref = runtime.<Integer>spawnShared(oneSlot(), () -> (message, context) -> {
                if (message == 1) {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("turn timed out");
                }
                delivered.add(message);
            });
            ref.ready().get(5, TimeUnit.SECONDS);
            var monitor = runtime.monitorDataHealth(ref);
            try {
                ref.send(1);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                ref.send(2);
                var producer = ref.sendAsync(3);
                assertFalse(producer.isDone());
                assertTrue(monitor.update(UNHEALTHY));
                var failed = assertThrows(ExecutionException.class, () -> producer.get(5, TimeUnit.SECONDS));
                assertInstanceOf(ActorRuntime.ActorUnhealthyException.class, failed.getCause());
                assertFalse(producer.cancel(false));
                for (var state : List.of(UNKNOWN, DEGRADED, UNHEALTHY)) {
                    assertTrue(monitor.update(state));
                    var denial = assertThrows(ActorRuntime.ActorUnhealthyException.class, () -> ref.send(4));
                    assertEquals(ActorRuntime.SendError.Reason.UNHEALTHY, denial.reason());
                    assertThrows(ActorRuntime.ActorUnhealthyException.class, () -> ref.trySend(5));
                    assertThrows(ActorRuntime.ActorUnhealthyException.class, () -> ref.sendAsync(6));
                }
                assertTrue(monitor.update(HEALTHY));
                assertFalse(ref.trySend(7), "message 2 still owns the only slot");
            } finally {
                release.countDown();
            }
            ref.drain().get(5, TimeUnit.SECONDS);
            assertTrue(ref.trySend(8));
            ref.drain().get(5, TimeUnit.SECONDS);
            assertEquals(List.of(1, 2, 8), delivered);
        } finally {
            release.countDown();
        }
    }

    @Test void aQuarantinedTargetCannotBeReopenedOrAffectItsPeer() throws Exception {
        var delivered = new CopyOnWriteArrayList<Integer>();
        try (var runtime = new ActorRuntime(); var other = new ActorRuntime()) {
            var ref = runtime.<Integer>spawnShared(() -> (value, ctx) -> delivered.add(value));
            var peer = runtime.<Integer>spawnShared(() -> (value, ctx) -> delivered.add(value));
            ref.ready().get(5, TimeUnit.SECONDS);
            var first = runtime.monitorDataHealth(ref);
            var second = runtime.monitorDataHealth(ref);
            assertThrows(ActorRuntime.ActorInvalidReferenceException.class, () -> other.monitorDataHealth(ref));
            assertTrue(first.quarantine());
            assertFalse(first.quarantine());
            assertFalse(second.update(HEALTHY));
            assertFalse(runtime.monitorDataHealth(ref).update(HEALTHY));
            assertThrows(ActorRuntime.ActorUnhealthyException.class, () -> ref.send(1));
            peer.send(42);
            peer.drain().get(5, TimeUnit.SECONDS);
            ref.stop();
            ref.getDone().get(5, TimeUnit.SECONDS);
            assertFalse(first.update(HEALTHY));
            assertThrows(ActorRuntime.ActorTerminatedException.class, () -> ref.send(2));
            assertEquals(List.of(42), delivered);
        }
    }

    @Test void codeReplacementRevokesTheOldMonitorAndCommitChecksHealthAgain() throws Exception {
        var delivered = new CopyOnWriteArrayList<Integer>();
        try (var runtime = new ActorRuntime()) {
            var ref = runtime.<Integer>spawnSharedTrusted(ctx -> (value, turn) -> delivered.add(value));
            ref.ready().get(5, TimeUnit.SECONDS);
            var stale = runtime.monitorDataHealth(ref);
            // The installed admission predicate runs after transport preparation.
            // Force a change right there to exercise the final publication check.
            var upgrade = ActorUpgrade.<Integer>same_schema((previous, ctx) -> (value, turn) -> delivered.add(value))
                    .admits_queued(value -> {
                        if (value == 9) assertTrue(runtime.monitorDataHealth(ref).update(UNHEALTHY));
                        return true;
                    });
            assertEquals(ActorUpgrade.Outcome.COMMITTED, ref.upgrade(upgrade).get(5, TimeUnit.SECONDS).outcome());
            assertFalse(stale.quarantine());
            assertThrows(ActorRuntime.ActorUnhealthyException.class, () -> ref.send(9));
            assertTrue(runtime.monitorDataHealth(ref).update(HEALTHY));
            ref.send(10);
            ref.drain().get(5, TimeUnit.SECONDS);
            assertEquals(List.of(10), delivered);
        }
    }

    @Test void anActorTurnCannotUseHostAuthority() throws Exception {
        var refused = new AtomicBoolean();
        try (var runtime = new ActorRuntime()) {
            var target = runtime.<Integer>spawnShared(() -> (value, ctx) -> {});
            target.ready().get(5, TimeUnit.SECONDS);
            var borrowed = runtime.monitorDataHealth(target);
            var sender = runtime.<Integer>spawnShared(() -> (value, ctx) -> {
                assertThrows(SecurityException.class, () -> runtime.monitorDataHealth(target));
                assertThrows(SecurityException.class, borrowed::quarantine);
                refused.set(true);
            });
            sender.send(1);
            sender.drain().get(5, TimeUnit.SECONDS);
            assertTrue(refused.get());
            assertTrue(target.trySend(42));
            target.drain().get(5, TimeUnit.SECONDS);
        }
    }
}
