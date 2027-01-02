package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Physical quiescence must precede final memory/stream/group teardown.
 * The deliberately noncooperative host turn is an injected test stand-in,
 * not an acceptable Oreslang trusted-actor behavior.
 */
@Timeout(15)
final class ActorRuntimeCloseQuiescenceTest {
    private static volatile CountDownLatch entered;
    private static volatile CountDownLatch release;

    @Test
    void timedOutCloseRetainsActorUntilCarrierExitsAndRetryCompletes() throws Exception {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
        ActorRuntime runtime = new ActorRuntime();
        try {
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(
                    () -> (message, context) -> {
                        entered.countDown();
                        boolean interrupted = false;
                        while (true) {
                            try {
                                if (release.await(10, TimeUnit.MILLISECONDS)) break;
                            } catch (InterruptedException ignored) {
                                // Explicitly simulate a host callback ignoring
                                // interruption after shutdownNow. Cancellation
                                // does NOT confer physical finalization.
                                interrupted = true;
                            }
                        }
                        if (interrupted) Thread.currentThread().interrupt();
                    });
            actor.send(1);
            assertTrue(entered.await(3, TimeUnit.SECONDS));

            IllegalStateException incomplete = assertThrows(
                    IllegalStateException.class, runtime::close);
            assertTrue(incomplete.getMessage().contains("did not observe full actor termination"));
            assertFalse(actor.done().isDone(),
                    "an active physical carrier must not have a completed actor DONE");

            release.countDown();
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(actor.done().isDone());
            // A retry after physical retirement can safely release retained
            // runtime resources. First close must not have zeroed them early.
            runtime.close();
        } finally {
            release.countDown();
            try { runtime.close(); } catch (IllegalStateException ignored) { }
        }
    }

    @Test
    void closeWaitsForACarrierThatExitsLateAfterEveryActorEnded() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        ActorRuntime runtime = new ActorRuntime();
        holdACarrier(runtime, held);
        // Longer than the limit for actors, well within the one for carriers.
        Thread releaser = Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException ignored) {
                // Releasing early only makes the test weaker, never wrong.
            }
            held.countDown();
        });
        try {
            assertDoesNotThrow(runtime::close);
            assertEquals(0, held.getCount(), "close returned while a carrier was still held");
        } finally {
            held.countDown();
            releaser.join();
        }
    }

    @Test
    void closeStillReportsACarrierThatNeverExits() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        ActorRuntime runtime = new ActorRuntime();
        holdACarrier(runtime, held);
        try {
            IllegalStateException incomplete = assertThrows(IllegalStateException.class, runtime::close);
            assertTrue(incomplete.getMessage().contains("0 actor(s) still running, dispatchersTerminated=false"),
                    incomplete::getMessage);
        } finally {
            held.countDown();
        }
        assertDoesNotThrow(runtime::close, "a later close must succeed once the carrier is gone");
    }

    @Test
    void anActorThatIsStillRunningIsReportedWithoutTheCarrierWait() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch held = new CountDownLatch(1);
        ActorRuntime runtime = new ActorRuntime();
        try {
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnShared(() -> (message, context) -> {
                running.countDown();
                awaitIgnoringInterrupts(held);
            });
            actor.send(1);
            assertTrue(running.await(3, TimeUnit.SECONDS));
            long start = System.nanoTime();
            IllegalStateException incomplete = assertThrows(IllegalStateException.class, runtime::close);
            long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(incomplete.getMessage().contains("1 actor(s) still running"), incomplete::getMessage);
            assertTrue(tookMillis < 4_000, "close waited " + tookMillis + " ms for an actor that cannot end");
        } finally {
            held.countDown();
        }
        assertDoesNotThrow(runtime::close);
    }

    /** Occupies one shared carrier with work that belongs to no actor and ignores interrupts. */
    private static void holdACarrier(ActorRuntime runtime, CountDownLatch until) throws Exception {
        var field = ActorRuntime.class.getDeclaredField("sharedDispatcher");
        field.setAccessible(true);
        CountDownLatch holding = new CountDownLatch(1);
        ((ExecutorService) field.get(runtime)).execute(() -> {
            holding.countDown();
            awaitIgnoringInterrupts(until);
        });
        assertTrue(holding.await(3, TimeUnit.SECONDS));
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // Stands in for a carrier that does not exit when asked to.
            }
        }
    }
}
