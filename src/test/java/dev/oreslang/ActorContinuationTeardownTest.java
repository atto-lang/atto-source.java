package dev.oreslang;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.OresScheduler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ActorContinuationTeardownTest {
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
