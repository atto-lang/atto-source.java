package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** stop() waits for an actor that only needs a thread, and soon reports one that something holds. */
@Timeout(120)
final class ActorStopOnBusyMachineTest {
    private static final String COUNTER = """
            define serial actor Counter as
              receive(ActorMail<int> mail): void {
                self.send(mail.value);
                return;
              }
            end

            pub routine main(): void { return; }
            """;

    private static ActorRuntime.ActorRef<Integer> blocker(ActorRuntime actors, CountDownLatch entered, CountDownLatch release) {
        var ref = actors.<Integer>spawnShared(() -> (message, context) -> {
            entered.countDown();
            release.await(60, TimeUnit.SECONDS);
        });
        ref.send(1);
        return ref;
    }

    private static long failedStopMillis(ActorRuntime.ActorRef<?> ref) {
        long begun = System.nanoTime();
        var failure = assertThrows(IllegalStateException.class, ref::stop);
        assertTrue(failure.getMessage().contains("did not finalize within the stop deadline"), failure::getMessage);
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun);
    }

    @Test
    void anActorWhoseLastTurnWaitsForAThreadIsStopped() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var counter = host.link("counter.atto", COUNTER);
            ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), counter, "Counter");
            host.spawned.add(ref);
            ref.ready().get(30, TimeUnit.SECONDS);
            var release = new CountDownLatch(1);
            try {
                // Blocked turns take every shared carrier: the last one that is sent does not start.
                CountDownLatch entered;
                int blocked = 0;
                do {
                    entered = new CountDownLatch(1);
                    blocker(host.actors, entered, release);
                    assertTrue(++blocked < 200, "the carriers are never all busy");
                } while (entered.await(1, TimeUnit.SECONDS));
                Thread.ofPlatform().start(() -> {
                    try { Thread.sleep(1_000); } catch (InterruptedException ignored) { }
                    release.countDown();
                });
                long begun = System.nanoTime();
                ref.stop();
                assertTrue(System.nanoTime() - begun > TimeUnit.MILLISECONDS.toNanos(500), "the stop had to wait for a thread");
                assertTrue(ref.awaitTermination(0, TimeUnit.NANOSECONDS));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aBlockedTurnIsStillReportedSoon() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (ActorRuntime actors = new ActorRuntime()) {
            var ref = blocker(actors, entered, release);
            try {
                assertTrue(entered.await(30, TimeUnit.SECONDS));
                long millis = failedStopMillis(ref);
                assertTrue(millis < 4_000, () -> "reported after " + millis + " ms");
            } finally {
                release.countDown();
            }
            assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void anOpenResourceIsStillReportedSoon() throws Exception {
        try (ActorRuntime actors = new ActorRuntime()) {
            var ref = actors.<Integer>spawn(() -> (message, context) -> { });
            ref.ready().get(30, TimeUnit.SECONDS);
            var open = actors.registerHostPhysicalResource(ref, ActorPhysicalRetirementRegistry.Kind.CHANNEL);
            long millis = failedStopMillis(ref);
            assertTrue(millis < 4_000, () -> "reported after " + millis + " ms");
            assertFalse(ref.awaitTermination(0, TimeUnit.NANOSECONDS));
            assertTrue(actors.settleHostPhysicalResource(ref, open, null));
            assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void aBlockedCallbackOfTheEndIsStillReportedSoon() throws Exception {
        var turnEntered = new CountDownLatch(1);
        var turnRelease = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (ActorRuntime actors = new ActorRuntime()) {
            var ref = blocker(actors, turnEntered, turnRelease);
            ref.done().whenCompleteRuntime((value, failure) -> {
                entered.countDown();
                try { release.await(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            });
            try {
                // The running turn makes the actor end on its own thread, not on the one that calls stop().
                assertTrue(turnEntered.await(30, TimeUnit.SECONDS));
                Thread.ofPlatform().start(() -> {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) { }
                    turnRelease.countDown();
                });
                long millis = failedStopMillis(ref);
                assertTrue(entered.await(0, TimeUnit.SECONDS), "the callback holds the actor");
                assertTrue(millis < 4_000, () -> "reported after " + millis + " ms");
            } finally {
                turnRelease.countDown();
                release.countDown();
            }
            assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS));
        }
    }
}
