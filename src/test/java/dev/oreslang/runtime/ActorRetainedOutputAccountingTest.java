package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

    private static Object field(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    @Test
    void terminalOutputAndDoneCallbacksDoNotHoldLifecycleMonitors() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(factory -> (message, turn) ->
                    turn.runtime().endCurrentActor());
            ref.ready().get(10, TimeUnit.SECONDS);
            var cells = (java.util.Map<?, ?>) field(runtime, "actors");
            Object cell = cells.get(ref.id());
            assertNotNull(cell);
            Object actorLock = field(cell, "lifecycleLock");
            Object runtimeLock = field(runtime, "runtimeLifecycleLock");
            var output = ref.outputs().next();
            assertFalse(output.isDone());
            var outputLocks = new AtomicReference<String>();
            var doneLocks = new AtomicReference<String>();
            output.whenCompleteRuntime((value, failure) -> outputLocks.set(
                    Thread.holdsLock(actorLock) + ":" + Thread.holdsLock(runtimeLock)));
            ref.done().whenCompleteRuntime((value, failure) -> doneLocks.set(
                    Thread.holdsLock(actorLock) + ":" + Thread.holdsLock(runtimeLock)));
            ref.send("stop");
            assertTrue(output.get(10, TimeUnit.SECONDS).done());
            ref.done().get(10, TimeUnit.SECONDS);
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertAll(
                    () -> assertEquals("false:false", outputLocks.get(),
                            "terminal output observer must run outside both lifecycle monitors"),
                    () -> assertEquals("false:false", doneLocks.get(),
                            "done observer must run outside both lifecycle monitors"));
        }
    }

    @Test
    void removedActorStillOwnsAdmissionAndRuntimeCloseUntilDoneNotificationReturns() throws Exception {
        var runtime = new ActorRuntime(IsolatePolicy.developer(), 1);
        var ref = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> { });
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closeEntered = new CountDownLatch(1);
        var closeReturned = new CountDownLatch(1);
        var stopFailure = new AtomicReference<Throwable>();
        var closeFailure = new AtomicReference<Throwable>();
        ref.done().whenCompleteRuntime((ignored, failure) -> {
            entered.countDown();
            boolean interrupted = false;
            for (;;) {
                try { release.await(); break; }
                catch (InterruptedException retry) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        });
        Thread stopper = Thread.ofPlatform().start(() -> {
            try { ref.stop(); }
            catch (Throwable failure) { stopFailure.set(failure); }
        });
        Thread closer = null;
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(0, runtime.actorCount(), "live directory retired before DONE notification");
            assertFalse(ref.awaitTermination(0, TimeUnit.NANOSECONDS));
            assertThrows(IllegalStateException.class,
                    () -> runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> { }),
                    "terminal notification still owns the sole admission slot");
            closer = Thread.ofPlatform().start(() -> {
                closeEntered.countDown();
                try { runtime.close(); }
                catch (Throwable failure) { closeFailure.set(failure); }
                finally { closeReturned.countDown(); }
            });
            assertTrue(closeEntered.await(10, TimeUnit.SECONDS));
            assertFalse(closeReturned.await(150, TimeUnit.MILLISECONDS),
                    "close must join the removed actor's in-flight notification");
        } finally {
            release.countDown();
            stopper.join(10_000);
            if (closer != null) closer.join(10_000);
            runtime.close();
        }
        assertFalse(stopper.isAlive());
        assertNotNull(closer);
        assertFalse(closer.isAlive());
        assertNull(stopFailure.get());
        assertNull(closeFailure.get());
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
    }

    @Test
    void physicalRetirementWaitsForWinningDoneNotificationToReturn() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(factory -> (message, turn) ->
                    turn.runtime().endCurrentActor());
            ref.ready().get(10, TimeUnit.SECONDS);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var returned = new AtomicBoolean();
            var callbackFailure = new AtomicReference<Throwable>();
            ref.done().whenCompleteRuntime((value, failure) -> {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        callbackFailure.set(new AssertionError("host did not release callback"));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    callbackFailure.set(interrupted);
                } finally {
                    returned.set(true);
                }
            });
            try {
                ref.send("stop");
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertTrue(ref.done().isDone(), "logical terminal result already committed");
                assertFalse(returned.get());
                assertFalse(ref.awaitTermination(0, TimeUnit.NANOSECONDS),
                        "physical barrier cannot precede notification drain");
                assertFalse(ref.tryClaimCleanRetirement(ref.address()));
            } finally {
                release.countDown();
            }
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(returned.get());
            assertNull(callbackFailure.get());
            assertTrue(ref.tryClaimCleanRetirement(ref.address()));
            assertFalse(ref.tryClaimCleanRetirement(ref.address()));
        }
    }
}
