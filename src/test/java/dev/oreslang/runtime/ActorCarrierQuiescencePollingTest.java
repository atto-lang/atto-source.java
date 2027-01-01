package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiler-backed ActorRuntime TurnExecutor tests, not a source-free model.
 * A processed mailbox alone never certifies the physical carrier has exited.
 */
@Timeout(15)
final class ActorCarrierQuiescencePollingTest {
    private static void eventuallyQuiescent(
            ActorRuntime runtime, ActorRuntime.ActorRef<?> actor) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!runtime.httpCarrierQuiescent(actor)
                && System.nanoTime() - deadline < 0) {
            Thread.sleep(5);
        }
        assertTrue(runtime.httpCarrierQuiescent(actor),
                "physical carrier failed to exit before test deadline");
    }

    @org.junit.jupiter.api.RepeatedTest(10)
    void stoppedStartupCarrierIsNotMistakenForQuiescence() throws Exception {
        var carrierEntered = new CountDownLatch(1);
        var allowStartup = new CountDownLatch(1);
        var first = new AtomicBoolean();
        ActorRuntime.TurnExecutor turnExecutor = task -> {
            if (first.compareAndSet(false, true)) {
                carrierEntered.countDown();
                try {
                    if (!allowStartup.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("startup gate deadline");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            task.run();
        };
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1,1,1,16), turnExecutor)) {
            ActorRuntime.ActorRef<Integer> actor =
                    runtime.spawnShared(() -> (message, context) -> { });
            try {
                actor.ready();
                assertTrue(carrierEntered.await(5, TimeUnit.SECONDS));
                assertFalse(runtime.httpCarrierQuiescent(actor),
                        "blocked initializer still holds its physical carrier");
                allowStartup.countDown();
                actor.ready().get(5, TimeUnit.SECONDS);
                eventuallyQuiescent(runtime, actor);
            } finally {
                allowStartup.countDown();
            }
        }
    }

    @org.junit.jupiter.api.RepeatedTest(10)
    void mailboxDrainDoesNotCertifyTurnExecutorExit() throws Exception {
        var processed = new CountDownLatch(1);
        var carrierHeld = new CountDownLatch(1);
        var releaseCarrier = new CountDownLatch(1);
        var first = new AtomicBoolean();
        ActorRuntime.TurnExecutor executor = turn -> {
            turn.run();
            if (processed.getCount()==0 && first.compareAndSet(false, true)) {
                carrierHeld.countDown();
                try {
                    if (!releaseCarrier.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("physical carrier gate deadline");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1,1,8,16), executor)) {
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(() ->
                    (message, context) -> processed.countDown());
            try {
                actor.send(1);
                assertTrue(processed.await(5, TimeUnit.SECONDS));
                assertTrue(carrierHeld.await(5, TimeUnit.SECONDS));
                assertTrue(actor.drain().isDone(),
                        "test must distinguish mailbox drain from physical leave");
                assertFalse(runtime.httpCarrierQuiescent(actor),
                        "mailbox drained, but TurnExecutor has not returned");
                releaseCarrier.countDown();
                eventuallyQuiescent(runtime, actor);
            } finally {
                releaseCarrier.countDown();
            }
        }
    }

    @Test
    void canceledActorRemainsNonquiescentUntilPhysicalStopFinishes() throws Exception {
        var processed = new CountDownLatch(1);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicBoolean();
        ActorRuntime.TurnExecutor executor = turn -> {
            turn.run();
            if (processed.getCount()==0 && first.compareAndSet(false, true)) {
                held.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("cancel carrier gate deadline");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1,1,1,16), executor)) {
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(() ->
                    (message, context) -> processed.countDown());
            try {
                actor.send(1);
                assertTrue(held.await(5, TimeUnit.SECONDS));
                actor.cancel();
                assertFalse(runtime.httpCarrierQuiescent(actor),
                        "logical cancellation cannot retire the physical carrier");
                release.countDown();
                assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
                eventuallyQuiescent(runtime, actor);
            } finally {
                release.countDown();
            }
        }
    }

    @org.junit.jupiter.api.RepeatedTest(10)
    void gracefulStopSealsActorMessagesAndAwaitsHeldCarrierExit() throws Exception {
        var processed = new CountDownLatch(1);
        var carrierHeld = new CountDownLatch(1);
        var releaseCarrier = new CountDownLatch(1);
        var first = new AtomicBoolean();
        ActorRuntime.TurnExecutor executor = turn -> {
            turn.run();
            if (processed.getCount() == 0 && first.compareAndSet(false, true)) {
                carrierHeld.countDown();
                try {
                    if (!releaseCarrier.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("graceful-stop carrier gate deadline");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 1, 16), executor)) {
            ActorRuntime.ActorRef<Integer> worker = runtime.spawnShared(() ->
                    (message, context) -> processed.countDown());
            try {
                worker.send(1);
                assertTrue(carrierHeld.await(5, TimeUnit.SECONDS));
                var done = worker.gracefulStop();
                assertFalse(done.isDone(), "logical drain is not physical exit");
                assertFalse(runtime.httpCarrierQuiescent(worker));
                assertThrows(RuntimeException.class, () -> worker.send(2),
                        "worker must reject new sends once gracefully sealed");
                releaseCarrier.countDown();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
                eventuallyQuiescent(runtime, worker);
                assertTrue(done.isDone(), "graceful stop must publish terminal receipt");
            } finally {
                releaseCarrier.countDown();
            }
        }
    }

    @org.junit.jupiter.api.RepeatedTest(12)
    void doneIsPublishedOnlyAfterTheCarrierHasReturned()
            throws Exception {
        // Finalization publishes DONE after the turn wrapper has released the
        // carrier, so a slow subscriber does not hold up quiescence.
        var callbackEntered = new CountDownLatch(1);
        var allowCallbackToReturn = new CountDownLatch(1);
        var callbackTimedOut = new AtomicBoolean();
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 1, 16),
                Runnable::run)) {
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(() ->
                    (message, context) -> context.self().stop());
            actor.done().whenCompleteRuntime((ignored, failure) -> {
                callbackEntered.countDown();
                try {
                    if (!allowCallbackToReturn.await(5, TimeUnit.SECONDS)) {
                        callbackTimedOut.set(true);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    callbackTimedOut.set(true);
                }
            });
            try {
                actor.send(1);
                assertTrue(callbackEntered.await(5, TimeUnit.SECONDS),
                        "actor never published its terminal callback");
                assertTrue(actor.done().isDone(),
                        "test must observe DONE before callback exits");
                assertTrue(runtime.httpCarrierQuiescent(actor),
                        "DONE was published before the carrier returned");
            } finally {
                allowCallbackToReturn.countDown();
            }
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            eventuallyQuiescent(runtime, actor);
            assertFalse(callbackTimedOut.get(), "terminal subscriber never exited");
        }
    }

    @Test
    void cannotObserveForeignRuntimeActor() throws Exception {
        try (ActorRuntime first = new ActorRuntime(
                    IsolatePolicy.developer(),
                    new ActorRuntime.DispatcherConfig(1,1,1,16), Runnable::run);
             ActorRuntime second = new ActorRuntime(
                    IsolatePolicy.developer(),
                    new ActorRuntime.DispatcherConfig(1,1,1,16), Runnable::run)) {
            ActorRuntime.ActorRef<Integer> actor = first.spawnShared(() ->
                    (message, context) -> {});
            assertThrows(ActorRuntime.ActorInvalidReferenceException.class,
                    () -> second.httpCarrierQuiescent(actor));
        }
    }

    /**
     * A turn lets go of its actor before its thread has left completely. If that
     * thread is paused in between, another one runs the next turn meanwhile.
     */
    @Test
    void theNextTurnMayStartWhileTheLastThreadStillLeaves() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var handled = new CountDownLatch(2);
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(() -> (message, context) -> handled.countDown());
            actor.ready().get(5, TimeUnit.SECONDS);
            eventuallyQuiescent(runtime, actor);
            actor.carriersLeaving.incrementAndGet(); // a paused thread
            actor.send(1);
            actor.send(2);
            assertTrue(handled.await(5, TimeUnit.SECONDS), () -> "alive " + actor.isAlive() + ", " + actor.failure());
            assertTrue(actor.isAlive());
            assertFalse(runtime.httpCarrierQuiescent(actor), "the paused thread has not left");
            actor.carriersLeaving.decrementAndGet();
            eventuallyQuiescent(runtime, actor);
        }
    }
}
