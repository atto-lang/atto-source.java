package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Runtime correspondence for independent retained output streams. */
@Timeout(45)
final class ActorRetainedOutputAccountingTest {
    private static ActorRuntime.ActorRef<String> retired(ActorRuntime runtime, String prefix, int count)
            throws Exception {
        var ref = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
            for (int i = 0; i < count; i++) {
                turn.runtime().emitCurrentActorOutput(prefix + i);
            }
            turn.runtime().endCurrentActor();
        });
        ref.ready().get(10, TimeUnit.SECONDS);
        ref.send("emit");
        ref.done().get(10, TimeUnit.SECONDS);
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
        assertTrue(ref.failure().isEmpty());
        return ref;
    }

    @Test
    void retiredStreamsRetainIndependentChargesUntilTheirOwnDrain() throws Exception {
        try (var runtime = new ActorRuntime()) {
            assertEquals(0L, runtime.actorMemoryBytes());
            var first = retired(runtime, "first-", 2);
            long firstCharge = runtime.actorMemoryBytes();
            assertTrue(firstCharge > 0L);
            var second = retired(runtime, "second-", 1);
            long combined = runtime.actorMemoryBytes();
            long secondCharge = combined - firstCharge;
            assertTrue(secondCharge > 0L);

            var item = first.outputs().tryNext().orElseThrow();
            assertEquals(first.id(), item.actorId());
            assertEquals(0L, item.sequence());
            assertEquals("first-0", item.value());
            long remaining = runtime.actorMemoryBytes();
            assertTrue(remaining < combined);
            assertTrue(remaining > secondCharge);

            var other = second.outputs().tryNext().orElseThrow();
            assertEquals(second.id(), other.actorId());
            assertEquals(0L, other.sequence());
            assertEquals("second-0", other.value());
            long firstRemaining = remaining - secondCharge;
            assertEquals(firstRemaining, runtime.actorMemoryBytes());
            assertTrue(second.outputs().tryNext().isEmpty());
            assertTrue(second.outputs().tryNext().isEmpty());
            assertEquals(firstRemaining, runtime.actorMemoryBytes());

            var last = first.outputs().tryNext().orElseThrow();
            assertEquals(first.id(), last.actorId());
            assertEquals(1L, last.sequence());
            assertEquals("first-1", last.value());
            assertEquals(0L, runtime.actorMemoryBytes());
            assertTrue(first.outputs().tryNext().isEmpty());
            assertTrue(first.outputs().tryNext().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }

    @Test
    void sealedPollKeepsUnreadEnvelopesRegisteredUntilPhysicalTeardown() throws Exception {
        var runtime = new ActorRuntime();
        try {
            var ref = retired(runtime, "sealed-", 2);
            var stream = ref.outputs();
            long charge = runtime.actorMemoryBytes();
            assertTrue(charge > 0L);
            var registryField = ActorRuntime.class.getDeclaredField("actorOutputStreams");
            registryField.setAccessible(true);
            var registry = (java.util.Set<?>) registryField.get(runtime);
            var drained = stream.getClass().getDeclaredMethod("physicallyDrained");
            drained.setAccessible(true);

            runtime.sealShutdownAdmission();
            assertTrue(stream.isDone());
            assertTrue(stream.tryNext().isEmpty(), "shutdown seals logical observation");
            assertTrue(stream.next().get(5, TimeUnit.SECONDS).done());
            assertFalse((boolean) drained.invoke(stream), "unread envelopes still exist");
            assertTrue(registry.contains(stream), "sealed poll must retain physical teardown ownership");
            assertEquals(charge, runtime.actorMemoryBytes());

            runtime.close();
            assertTrue((boolean) drained.invoke(stream), "teardown must physically drain the channel");
            assertFalse(registry.contains(stream));
            assertEquals(0L, runtime.actorMemoryBytes());
        } finally {
            runtime.close();
        }
    }

    @Test
    void cancelledPendingReadDoesNotConsumeLaterOutputCharge() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                turn.runtime().emitCurrentActorOutput("after-cancel");
                turn.runtime().endCurrentActor();
            });
            ref.ready().get(10, TimeUnit.SECONDS);
            var pending = ref.outputs().next();
            assertTrue(pending.cancel(false));
            assertTrue(pending.isCancelled());
            ref.send("emit");
            ref.done().get(10, TimeUnit.SECONDS);
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            long retained = runtime.actorMemoryBytes();
            assertTrue(retained > 0L, "cancelled reader must not refund an unread output");
            assertTrue(pending.isCancelled());
            var item = ref.outputs().tryNext().orElseThrow();
            assertEquals(ref.id(), item.actorId());
            assertEquals(0L, item.sequence());
            assertEquals("after-cancel", item.value());
            assertEquals(0L, runtime.actorMemoryBytes());
            assertTrue(ref.outputs().tryNext().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }
}
