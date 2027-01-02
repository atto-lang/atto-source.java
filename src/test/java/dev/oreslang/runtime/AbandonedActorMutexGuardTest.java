package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A mutex guard that an actor never released is released when the actor has stopped.
 * Otherwise a SharedMutex stays locked for good, and the process-wide live count keeps
 * the interpreter scanning for guards after every statement.
 */
@Timeout(20)
class AbandonedActorMutexGuardTest {
    private static ActorRuntime runtime() {
        return new ActorRuntime(IsolatePolicy.developer(), new ActorRuntime.DispatcherConfig(2, 2, 1));
    }

    private static void awaitStopped(ActorRuntime.ActorRef<?> ref) throws Exception {
        try {
            ref.done().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException failedActor) {
            // The actor's own failure is not under test.
        }
    }

    @Test
    void stoppedActorReleasesItsLocalGuard() throws Exception {
        long base = OresMutex.liveGuardCount();
        try (ActorRuntime runtime = runtime()) {
            var held = new CountDownLatch(1);
            var guard = new AtomicReference<OresMutex.Guard<int[]>>();
            var actor = runtime.<String>spawn(() -> {
                var mutex = OresMutex.local(new int[] {9});
                return (message, context) -> {
                    guard.set(mutex.lock());
                    held.countDown();
                };
            });
            actor.send("hold");
            assertTrue(held.await(5, TimeUnit.SECONDS));
            assertEquals(base + 1, OresMutex.liveGuardCount());
            runtime.stop(actor);
            awaitStopped(actor);
            assertTrue(guard.get().released());
            assertEquals(base, OresMutex.liveGuardCount());
        }
    }

    @Test
    void failedActorReleasesItsSharedGuardAndPoisonsTheMutex() throws Exception {
        long base = OresMutex.liveGuardCount();
        var shared = OresMutex.shared(new int[] {1});
        try (ActorRuntime runtime = runtime()) {
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                shared.tryLock().orElseThrow().value()[0] = 2;
                throw new IllegalStateException("stopped halfway through an update");
            });
            actor.send("hold");
            awaitStopped(actor);
            assertEquals(base, OresMutex.liveGuardCount());
            assertTrue(shared.isPoisoned(), "an interrupted update must not look like a finished one");
            assertThrows(OresMutex.PoisonedMutexException.class, shared::tryLock);
            assertEquals(2, shared.<Integer>recover(value -> value[0]));
            shared.lock().release();
        }
    }

    @Test
    void waiterBehindAStoppedActorIsToldTheMutexIsPoisoned() throws Exception {
        long base = OresMutex.liveGuardCount();
        var shared = OresMutex.shared(new int[] {1});
        try (ActorRuntime runtime = runtime()) {
            var held = new CountDownLatch(1);
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                shared.tryLock().orElseThrow();
                held.countDown();
            });
            actor.send("hold");
            assertTrue(held.await(5, TimeUnit.SECONDS));
            CompletableFuture<OresMutex.Guard<int[]>> waiter = shared.lockAsync();
            assertFalse(waiter.isDone());
            runtime.stop(actor);
            var failure = assertThrows(ExecutionException.class, () -> waiter.get(10, TimeUnit.SECONDS));
            assertInstanceOf(OresMutex.PoisonedMutexException.class, failure.getCause());
            awaitStopped(actor);
            assertEquals(base, OresMutex.liveGuardCount());
        }
    }

    @Test
    void grantThatArrivesAfterTheActorStoppedGoesToTheNextWaiter() throws Exception {
        long base = OresMutex.liveGuardCount();
        var shared = OresMutex.shared(new int[] {1});
        try (ActorRuntime runtime = runtime()) {
            var holder = shared.lock();
            var request = new AtomicReference<CompletableFuture<OresMutex.Guard<int[]>>>();
            var asked = new CountDownLatch(1);
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                request.set(shared.lockAsync());
                asked.countDown();
            });
            actor.send("ask");
            assertTrue(asked.await(5, TimeUnit.SECONDS));
            runtime.stop(actor);
            awaitStopped(actor);

            var next = new AtomicReference<CompletableFuture<OresMutex.Guard<int[]>>>();
            var other = new Thread(() -> next.set(shared.lockAsync()));
            other.start();
            other.join(5_000);
            holder.release();
            assertTrue(request.get().isCompletedExceptionally());
            var guard = next.get().get(10, TimeUnit.SECONDS);
            assertEquals(base + 1, OresMutex.liveGuardCount());
            guard.release();
            assertFalse(shared.isPoisoned(), "the stopped actor never held the mutex");
            assertEquals(base, OresMutex.liveGuardCount());
        }
    }

    @Test
    void releasedGuardsAreNotTouchedAgainOnStop() throws Exception {
        long base = OresMutex.liveGuardCount();
        var shared = OresMutex.shared(new int[] {1});
        try (ActorRuntime runtime = runtime()) {
            var done = new CountDownLatch(1);
            var actor = runtime.<String>spawnShared(() -> {
                var local = OresMutex.local(new int[] {1});
                return (message, context) -> {
                    for (int i = 0; i < 100; i++) {
                        local.lock().release();
                        shared.tryLock().orElseThrow().release();
                    }
                    done.countDown();
                };
            });
            actor.send("work");
            assertTrue(done.await(5, TimeUnit.SECONDS));
            var held = shared.lock();
            runtime.stop(actor);
            awaitStopped(actor);
            assertFalse(held.released(), "another owner's guard must survive the stop");
            assertEquals(base + 1, OresMutex.liveGuardCount());
            held.release();
            assertFalse(shared.isPoisoned());
            assertEquals(base, OresMutex.liveGuardCount());
        }
    }
}
