package dev.oreslang;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.OresScheduler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ActorContinuationTeardownTest {
    @Test
    void concurrentHostStopCannotAdmitFreshActorSourceWork()
            throws Exception {
        var config = new ActorRuntime.DispatcherConfig(1, 2, 64, 16);
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), config)) {
            CountDownLatch inActorTurn = new CountDownLatch(1);
            CountDownLatch releaseTurn = new CountDownLatch(1);
            AtomicInteger rejectedAdmissions = new AtomicInteger();
            AtomicInteger guestSourceStarts = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();

            var actor = runtime.<Integer>spawnShared(() -> (message, context) -> {
                inActorTurn.countDown();
                try {
                    assertTrue(releaseTurn.await(5, TimeUnit.SECONDS));
                    try {
                        context.runtime().startActorTask(resume -> {
                            guestSourceStarts.incrementAndGet();
                            return OresScheduler.done(null);
                        });
                        unexpected.set(new AssertionError(
                                "fresh source task was admitted after STOP"));
                    } catch (ActorRuntime.ActorTerminatedException expected) {
                        rejectedAdmissions.incrementAndGet();
                    }
                } catch (Throwable failure) {
                    unexpected.compareAndSet(null, failure);
                }
            });
            actor.send(1);
            assertTrue(inActorTurn.await(5, TimeUnit.SECONDS));
            // Host stop waits for physical carrier finalization. It must run
            // on another host thread while this test controls the blocked
            // actor turn; otherwise the test deadlocks before releasing it.
            java.util.concurrent.ExecutorService stopper =
                    java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                        Thread thread = new Thread(r, "test-host-stop");
                        thread.setDaemon(true);
                        return thread;
                    });
            try {
                java.util.concurrent.Future<?> stopResult =
                        stopper.submit((java.util.concurrent.Callable<Void>) () -> {
                            actor.stop();
                            return null;
                        });
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (actor.isAlive() && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                    assertFalse(actor.isAlive(),
                            "STOP must seal admission before releasing the actor turn");
                } finally {
                    releaseTurn.countDown();
                }
                stopResult.get(10, TimeUnit.SECONDS);
            } finally {
                stopper.shutdownNow();
                assertTrue(stopper.awaitTermination(5, TimeUnit.SECONDS));
            }
            assertTrue(actor.awaitTermination(10, TimeUnit.SECONDS));
            assertNull(unexpected.get(), "STOP must reject registration deterministically");
            assertEquals(1, rejectedAdmissions.get());
            assertEquals(0, guestSourceStarts.get(),
                    "no post-STOP task may execute even if its carrier was active");
        }
    }

    @Test
    void gracefulStopCancelsQueuedSourceTasksWithoutRunningThem() throws Exception {
        var config = new ActorRuntime.DispatcherConfig(1, 2, 64, 16);
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), config)) {
            int tasks = 256;
            CountDownLatch entered = new CountDownLatch(1);
            AtomicInteger taskBodies = new AtomicInteger();

            var ref = runtime.<Integer>spawnShared(() -> (message, context) -> {
                entered.countDown();
                for (int i = 0; i < tasks; i++) {
                    context.runtime().startActorTask(resume -> {
                        taskBodies.incrementAndGet();
                        return OresScheduler.done(null);
                    });
                }
                context.self().stop();
            });

            ref.send(1);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0, taskBodies.get(),
                    "source continuations queued behind a stopped actor must not run");
        }
    }

    @Test
    void stoppedActorFuturesSettleWithoutExecutingAndSiblingContinues() throws Exception {
        var config = new ActorRuntime.DispatcherConfig(1, 2, 64, 16);
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), config)) {
            var abandoned = new java.util.concurrent.ConcurrentLinkedQueue<
                    dev.oreslang.runtime.OresFuture<Integer>>();
            var siblingResults = new java.util.concurrent.ConcurrentLinkedQueue<
                    dev.oreslang.runtime.OresFuture<Integer>>();
            var siblingStarted = new CountDownLatch(1);
            AtomicInteger stoppedBodies = new AtomicInteger();
            AtomicInteger siblingBodies = new AtomicInteger();
            var sibling = runtime.<Integer>spawnShared(() -> (message, context) -> {
                siblingResults.add(context.runtime().startActorTask(resume -> {
                    siblingBodies.incrementAndGet();
                    return OresScheduler.done(message);
                }));
                siblingStarted.countDown();
            });
            var stopped = runtime.<Integer>spawnShared(() -> (message, context) -> {
                for (int i = 0; i < 32; i++) {
                    abandoned.add(context.runtime().startActorTask(resume -> {
                        stoppedBodies.incrementAndGet();
                        return OresScheduler.done(99);
                    }));
                }
                context.self().stop();
            });
            stopped.send(1);
            assertTrue(stopped.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(stopped.failure().isEmpty());
            assertEquals(32, abandoned.size());
            for (var future : abandoned) {
                assertTrue(future.isDone(), "terminal observer must not precede task settlement");
                assertTrue(future.isCancelled(), "queued task cancelled, not successful");
            }
            assertEquals(0, stoppedBodies.get());
            sibling.send(42);
            assertTrue(siblingStarted.await(5, TimeUnit.SECONDS));
            assertEquals(42, siblingResults.element().get(5, TimeUnit.SECONDS));
            assertEquals(1, siblingBodies.get());
            sibling.stop();
            assertTrue(sibling.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(sibling.failure().isEmpty());
        }
    }
}
