package dev.oreslang.runtime;

import dev.oreslang.runtime.ActorUpgrade.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec ch. 27 rule 19: mail that only the old code can read is finished by the
 * old code before the switch, and is never lost unless CANCEL says so.
 */
@Timeout(60)
final class ActorUpgradeOldMailTest {
    /** The next version has no "old:" messages. */
    private static final Predicate<String> NEXT_READS = message -> !message.startsWith("old:");

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(2);
        }
    }

    /** Logs "version:message". "block" holds its turn until {@link #release}; "park" leaves a Future open. */
    private static final class Log {
        final List<String> seen = new CopyOnWriteArrayList<>();
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final OresFuture<String> parked = new OresFuture<>();

        ActorRuntime.Behavior<String> version(String name) {
            return (message, turn) -> {
                seen.add(name + ":" + message);
                if (message.endsWith("block")) {
                    blocked.countDown();
                    assertTrue(release.await(20, TimeUnit.SECONDS));
                }
                if (message.equals("park")) {
                    ActorRuntime actors = turn.runtime();
                    actors.enqueueOnCompletion(parked, actors.captureCurrentContinuationTarget(),
                            (value, failure) -> seen.add(name + ":unparked"));
                }
            };
        }

        ActorUpgrade<String> to(String name) {
            return ActorUpgrade.<String>same_schema((previous, context) -> version(name));
        }
    }

    private static void assertClosed(org.junit.jupiter.api.function.Executable send) {
        var refused = assertThrows(ActorRuntime.ActorMessageClosedException.class, send);
        assertEquals(ActorRuntime.SendError.Reason.MESSAGE_CLOSED, refused.reason());
    }

    @Test
    void theOldCodeHandlesMailUpToTheLastOldMessage() throws Exception {
        Log log = new Log();
        List<String> lost = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            for (String message : List.of("a", "old:1", "b", "old:2", "c", "d")) ref.send(message);
            var upgrade = ref.upgrade(log.to("v2").admits_queued(NEXT_READS).on_rejected(mail -> lost.add(mail.value())));
            ref.send("e");
            log.release.countDown();

            ActorUpgrade.Result result = upgrade.get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            await(() -> log.seen.size() == 8, "all mail");
            assertEquals(List.of("v1:block", "v1:a", "v1:old:1", "v1:b", "v1:old:2", "v2:c", "v2:d", "v2:e"), log.seen);
            assertEquals(0, result.rejectedMail());
            assertEquals(List.of(), lost, "nothing is rejected without CANCEL");
        }
    }

    @Test
    void sendsAreCheckedFromTheRequestOn() throws Exception {
        Log log = new Log();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            // v2 does not know "new:" messages yet; v3 does, and no longer knows "old:".
            assertEquals(Outcome.COMMITTED, ref.upgrade(log.to("v2")
                    .admits_queued(message -> !message.startsWith("new:"))).get(10, TimeUnit.SECONDS).outcome());
            assertClosed(() -> ref.send("new:0"));
            ref.send("old:block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));

            var upgrade = ref.upgrade(log.to("v3").admits_queued(NEXT_READS));
            assertClosed(() -> ref.send("old:1"));
            assertClosed(() -> ref.trySend("old:2"));
            var later = assertThrows(ExecutionException.class, () -> {
                try {
                    ref.sendAsync("old:3").get(10, TimeUnit.SECONDS);
                } catch (ActorRuntime.ActorMessageClosedException atOnce) {
                    throw new ExecutionException(atOnce);
                }
            });
            assertInstanceOf(ActorRuntime.ActorMessageClosedException.class, later.getCause());
            var full = assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> ref.send("new:1"));
            assertEquals(ActorRuntime.SendError.Reason.MAILBOX_FULL, full.reason());
            assertFalse(ref.trySend("new:2"), "may be tried again");
            ref.send("both");
            log.release.countDown();

            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertTrue(ref.trySend("new:3"));
            assertClosed(() -> ref.send("old:4"));
            await(() -> log.seen.size() == 3, "all mail");
            assertEquals(List.of("v2:old:block", "v3:both", "v3:new:3"), log.seen);
        }
    }

    /** The mailbox is full when the producer asks, so its message is only judged when a slot frees up. */
    @Test
    void aProducerThatWaitedForRoomIsCheckedWhenItGetsIt() throws Exception {
        Log log = new Log();
        IsolatePolicy policy = IsolatePolicy.developer();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            int queued = 0;
            while (ref.trySend("fill")) queued++;
            assertTrue(queued <= policy.maxMailboxMessages());
            var old = ref.sendAsync("old:late");
            var both = ref.sendAsync("late");
            assertFalse(old.isDone());
            var upgrade = ref.upgrade(log.to("v2").admits_queued(NEXT_READS));
            log.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            var refused = assertThrows(ExecutionException.class, () -> old.get(10, TimeUnit.SECONDS));
            assertInstanceOf(ActorRuntime.ActorMessageClosedException.class, refused.getCause());
            both.get(10, TimeUnit.SECONDS);
            int expected = queued + 2;
            await(() -> log.seen.size() == expected, "all mail");
            assertFalse(log.seen.toString().contains("old:"));
            assertEquals("v2:late", log.seen.getLast());
        }
    }

    @Test
    void anExpiredDeadlineKeepsTheOldCodeAndAllItsMail() throws Exception {
        Log log = new Log();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("old:block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            for (String message : List.of("a", "old:1", "b")) ref.send(message);
            ActorUpgrade.Result result = ref.upgrade(log.to("v2").admits_queued(NEXT_READS)
                    .drain_deadline(Duration.ofMillis(100))).get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, result.outcome());
            assertEquals(1, result.codeGeneration());
            assertEquals(0, result.rejectedMail());
            ref.send("old:2"); // v1 stays, so its messages are welcome again
            log.release.countDown();
            await(() -> log.seen.size() == 5, "all mail");
            assertEquals(List.of("v1:old:block", "v1:a", "v1:old:1", "v1:b", "v1:old:2"), log.seen);

            assertEquals(Outcome.COMMITTED, ref.upgrade(log.to("v2").admits_queued(NEXT_READS))
                    .get(10, TimeUnit.SECONDS).outcome(), "a later attempt is free to succeed");
        }
    }

    /** The old mail is done, but a Future of the old code stays open until after the deadline. */
    @Test
    void theDeadlineAlsoCoversTheDrainAfterTheOldMail() throws Exception {
        Log log = new Log();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            for (String message : List.of("park", "old:1", "a")) ref.send(message);
            var upgrade = ref.upgrade(log.to("v2").admits_queued(NEXT_READS).drain_deadline(Duration.ofMillis(500)));
            log.release.countDown();
            await(() -> log.seen.size() == 3, "old mail");
            assertFalse(upgrade.isDone());
            assertEquals(List.of("v1:block", "v1:park", "v1:old:1"), log.seen, "the rest is frozen while v1 drains");
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, upgrade.get(10, TimeUnit.SECONDS).outcome());
            await(() -> log.seen.size() == 4, "admission resumed");
            assertEquals("v1:a", log.seen.getLast());
            log.parked.completeFromRuntime("done");
        }
    }

    @Test
    void cancelCountsAndReportsTheOldMailItCutsShort() throws Exception {
        Log log = new Log();
        List<String> lost = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("old:block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            for (String message : List.of("a", "old:1", "b", "old:2", "c")) ref.send(message);
            var upgrade = ref.upgrade(log.to("v2").admits_queued(NEXT_READS)
                    .on_rejected(mail -> lost.add(mail.value()))
                    .drain_deadline(Duration.ofMillis(300))
                    .on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL));
            Thread.sleep(400); // past the first deadline, before the second
            log.release.countDown();
            ActorUpgrade.Result result = upgrade.get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            assertEquals(2, result.rejectedMail());
            assertEquals(List.of("old:1", "old:2"), lost);
            await(() -> log.seen.size() == 4, "readable mail");
            assertEquals(List.of("v1:old:block", "v2:a", "v2:b", "v2:c"), log.seen);
        }
    }

    /** CANCEL rolls back after its second deadline. It must not have thrown any mail away by then. */
    @Test
    void aCancelThatRollsBackLosesNothing() throws Exception {
        Log log = new Log();
        List<String> lost = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            ref.send("old:1");
            ref.send("a");
            ActorUpgrade.Result result = ref.upgrade(log.to("v2").admits_queued(NEXT_READS)
                    .on_rejected(mail -> lost.add(mail.value()))
                    .drain_deadline(Duration.ofMillis(60))
                    .on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL)).get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, result.outcome());
            assertEquals(0, result.rejectedMail());
            log.release.countDown();
            await(() -> log.seen.size() == 3, "all mail");
            assertEquals(List.of("v1:block", "v1:old:1", "v1:a"), log.seen);
            assertEquals(List.of(), lost);
        }
    }

    /** The caller gets the failure, and the upgrade has not begun. */
    @Test
    void aPredicateThatFailsChangesNothing() throws Exception {
        Log log = new Log();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
            ref.send("block");
            assertTrue(log.blocked.await(10, TimeUnit.SECONDS));
            ref.send("a");
            assertThrows(ArithmeticException.class, () -> ref.upgrade(log.to("v2")
                    .admits_queued(message -> { throw new ArithmeticException("no"); })));
            log.release.countDown();
            ref.send("old:b");
            await(() -> log.seen.size() == 3, "all mail");
            assertEquals(List.of("v1:block", "v1:a", "v1:old:b"), log.seen);
            assertEquals(Outcome.COMMITTED, ref.upgrade(log.to("v2").admits_queued(NEXT_READS))
                    .get(10, TimeUnit.SECONDS).outcome(), "a later attempt is free to succeed");
        }
    }

    /** Every accepted message runs once, in its sender's order, and an old one never on the new code. */
    @Test
    void concurrentSendersLoseNothing() throws Exception {
        int senders = 4;
        for (int round = 0; round < 25; round++) {
            Log log = new Log();
            List<List<String>> accepted = new ArrayList<>();
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            AtomicBoolean upgraded = new AtomicBoolean();
            try (ActorRuntime runtime = new ActorRuntime()) {
                var ref = runtime.<String>spawnSharedTrusted(context -> log.version("v1"));
                List<Thread> threads = new ArrayList<>();
                CountDownLatch started = new CountDownLatch(senders);
                for (int s = 0; s < senders; s++) {
                    String prefix = (char) ('p' + s) + "";
                    List<String> mine = new ArrayList<>();
                    accepted.add(mine);
                    threads.add(Thread.ofPlatform().start(() -> {
                        int after = 0;
                        for (int i = 0; after < 20 && failures.isEmpty(); i++) {
                            if (upgraded.get()) after++;
                            String message = (i % 3 == 0 ? "old:" : "new:") + prefix + i;
                            try {
                                if (i % 2 == 0) ref.send(message);
                                else ref.sendAsync(message).get(20, TimeUnit.SECONDS);
                                mine.add(message);
                            } catch (ActorRuntime.ActorMessageClosedException | ActorRuntime.ActorMailboxFullException refused) {
                                // told at once, so it is not lost
                            } catch (ExecutionException refused) {
                                if (!(refused.getCause() instanceof ActorRuntime.ActorMessageClosedException)) {
                                    failures.add(refused);
                                }
                            } catch (Throwable failure) {
                                failures.add(failure);
                            }
                            if (i == 5) started.countDown();
                        }
                    }));
                }
                assertTrue(started.await(20, TimeUnit.SECONDS));
                ActorUpgrade.Result result = ref.upgrade(log.to("v2").admits_queued(NEXT_READS)
                        .drain_deadline(Duration.ofSeconds(20))).get(25, TimeUnit.SECONDS);
                upgraded.set(true);
                assertEquals(Outcome.COMMITTED, result.outcome());
                assertEquals(0, result.rejectedMail());
                for (Thread thread : threads) thread.join(20_000);
                assertEquals(List.of(), failures);
                ref.drain().get(20, TimeUnit.SECONDS);
            }
            int switched = (int) log.seen.stream().filter(entry -> entry.startsWith("v1:")).count();
            assertTrue(log.seen.stream().skip(switched).allMatch(entry -> entry.startsWith("v2:new:")),
                    "v1 never runs after v2, and v2 gets no old mail");
            assertTrue(switched < log.seen.size(), "v2 ran");
            for (int s = 0; s < senders; s++) {
                String prefix = (char) ('p' + s) + "";
                assertEquals(accepted.get(s), log.seen.stream().map(entry -> entry.substring(3))
                        .filter(message -> message.startsWith(prefix, 4)).toList());
            }
        }
    }
}
