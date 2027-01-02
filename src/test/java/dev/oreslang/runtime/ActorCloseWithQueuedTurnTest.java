package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** A runtime that closes while an actor's next step waits for a carrier must still end that actor. */
final class ActorCloseWithQueuedTurnTest {
    /** {@code ready}: what the task waits for has arrived, so its next step is queued. */
    @ParameterizedTest @Timeout(20)
    @ValueSource(booleans = {false, true})
    void closeEndsTheActor(boolean ready) throws Exception {
        var runtime = new ActorRuntime(IsolatePolicy.developer(), new ActorRuntime.DispatcherConfig(1, 1, 64));
        var answer = new OresFuture<Void>();
        var waiting = new CountDownLatch(1);
        var resumed = new AtomicBoolean();
        var result = new AtomicReference<OresFuture<Void>>();
        var actor = runtime.<String>spawnShared(() -> (message, context) -> {
            result.set(runtime.startActorTask(resume -> {
                if (!resume.initial()) {
                    resumed.set(true);
                    return OresScheduler.done(null);
                }
                waiting.countDown();
                return OresScheduler.await(answer);
            }));
        });
        actor.send("start");
        assertTrue(waiting.await(5, TimeUnit.SECONDS));

        // The only carrier is taken, so nothing queued from here on gets to run.
        var held = new CountDownLatch(1);
        runtime.<String>spawnShared(() -> (message, context) -> {
            held.countDown();
            new CountDownLatch(1).await(); // until the close interrupts it
        }).send("hold");
        assertTrue(held.await(5, TimeUnit.SECONDS));
        if (ready) answer.completeFromRuntime(null);

        long start = System.nanoTime();
        runtime.close();
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        assertTrue(actor.awaitTermination(0, TimeUnit.SECONDS), "the actor has ended");
        assertTrue(result.get().isDone(), "its task has ended");
        assertFalse(resumed.get(), "no actor code runs after the close");
    }

    /**
     * Close takes no new mail, but a step that is already queued still gets its turn.
     * @param stopped the actor is already stopping, so the step is its task's cleanup
     */
    @ParameterizedTest @Timeout(20)
    @ValueSource(booleans = {false, true})
    void closeLetsAQueuedStepFinish(boolean stopped) throws Exception {
        var runtime = new ActorRuntime(IsolatePolicy.developer(), new ActorRuntime.DispatcherConfig(1, 1, 64));
        var answer = new OresFuture<Void>();
        var waiting = new CountDownLatch(1);
        var resumed = new AtomicBoolean();
        var actor = runtime.<String>spawnShared(() -> (message, context) -> {
            runtime.startActorTask((OresScheduler.CleanupAwareTask<Void>) resume -> {
                if (!resume.initial()) {
                    resumed.set(true);
                    return OresScheduler.done(null);
                }
                waiting.countDown();
                return OresScheduler.await(answer);
            });
        });
        actor.send("start");
        assertTrue(waiting.await(5, TimeUnit.SECONDS));

        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = runtime.<String>spawnShared(() -> (message, context) -> {
            if (!message.equals("hold")) return;
            held.countDown();
            release.await();
        });
        holder.send("hold");
        assertTrue(held.await(5, TimeUnit.SECONDS));
        // The stop gives up waiting, because the cleanup has no carrier yet.
        if (stopped) assertThrows(IllegalStateException.class, () -> runtime.stop(actor));
        else answer.completeFromRuntime(null);

        // The only carrier comes free once the close has begun to refuse mail.
        var refusal = new AtomicReference<Throwable>();
        var sender = Thread.ofPlatform().start(() -> {
            try {
                while (true) {
                    holder.send("more");
                    Thread.sleep(1);
                }
            } catch (Throwable refused) {
                refusal.set(refused);
                release.countDown();
            }
        });
        runtime.close();
        sender.join();
        assertInstanceOf(ActorRuntime.ActorSealedException.class, refusal.get());
        assertTrue(resumed.get(), "the queued step ran");
    }

    /** The actor stops while its task's next step is being handed over, and then the step is refused. */
    @Test @Timeout(20)
    void theStoppingActorHearsOfATaskThatLetsGoLast() {
        var answer = new OresFuture<Void>();
        var scheduler = new AtomicReference<OresScheduler>();
        var heard = new AtomicInteger();
        var started = new AtomicBoolean();
        scheduler.set(OresScheduler.runtimeOwned("close-test", 1, turn -> {
            if (started.compareAndSet(false, true)) {
                turn.run();
                return;
            }
            scheduler.get().sealActorStopAdmission(heard::incrementAndGet).run();
            assertEquals(0, heard.get(), "this step still holds the task");
            throw new RejectedExecutionException("closing");
        }));
        var result = scheduler.get().start(resume ->
                resume.initial() ? OresScheduler.await(answer) : OresScheduler.done(null));
        answer.completeFromRuntime(null);

        assertTrue(result.isDone());
        assertTrue(scheduler.get().actorStopPhysicallyQuiescent());
        assertTrue(heard.get() > 0, "the actor waits for this call");
    }
}
