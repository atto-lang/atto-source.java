package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.SupervisorStrategy.ChildSpec;
import dev.oreslang.runtime.SupervisorStrategy.Children;
import dev.oreslang.runtime.SupervisorStrategy.Mode;
import dev.oreslang.runtime.SupervisorStrategy.Restart;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Mail that was accepted but never started survives a restart, or is counted (spec chapter 18). */
@Timeout(60)
final class ActorInstanceMailTest {
    private static final IsolatePolicy POLICY = IsolatePolicy.developer();
    private static final IsolatePolicy TINY_MAILBOX = new IsolatePolicy(
            POLICY.capabilities(), POLICY.maxHeapBytes(), 2, POLICY.maxWallTime());
    /**
     * Some workers here block their thread on purpose, and a queued turn can wait
     * behind a blocked thread. Default pools are too small for that on small machines.
     */
    private static final ActorRuntime.DispatcherConfig THREADS =
            new ActorRuntime.DispatcherConfig(8, 8, 64, 4_096);

    // Child factories must be stateless, so workers report through test-owned statics.
    private static final Queue<String> STARTED = new ConcurrentLinkedQueue<>();
    private static volatile CountDownLatch entered;
    private static volatile CountDownLatch letGo;

    @BeforeEach
    void reset() {
        STARTED.clear();
        entered = new CountDownLatch(1);
        letGo = new CountDownLatch(1);
    }

    private static ActorRuntime.Behavior<String> worker(ActorRuntime.ActorContext<String> context) {
        return (message, turn) -> {
            STARTED.add(message);
            if (message.startsWith("hold")) {
                entered.countDown();
                if (!letGo.await(20, TimeUnit.SECONDS)) throw new AssertionError("never let go");
            }
            if (message.endsWith("fail")) throw new IllegalStateException("injected worker failure");
        };
    }

    private static ChildSpec<String> spec(String name, ActorRuntime.ActorKind kind, Restart restart) {
        return new ChildSpec<>(name, kind, POLICY, restart, ActorInstanceMailTest::worker);
    }

    private static ActorRuntime.ActorRef<String> supervise(
            ActorRuntime runtime, Mode mode, int budget, Children children, ChildSpec<?>... specs)
            throws Exception {
        ActorRuntime.ActorRef<String> supervisor = runtime.spawnShared(SupervisorStrategy.<String>supervisor(
                mode, budget, Duration.ofMinutes(5), List.of(specs), children));
        supervisor.ready().get(5, TimeUnit.SECONDS);
        return supervisor;
    }

    private static ActorRuntime.ActorInstance<String> instance(Children children, String name) {
        return children.instance(name, String.class).orElseThrow();
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(1);
        }
    }

    private static List<String> numbered(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> "m" + i).toList();
    }

    @ParameterizedTest
    @EnumSource(value = ActorRuntime.ActorKind.class, names = {"SHARED", "PRIVATE"})
    void queuedMailAndMailSentDuringTheRestartArriveInOrder(ActorRuntime.ActorKind kind) throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, Mode.ONE_FOR_ONE, 5, children, spec("a", kind, Restart.PERMANENT));
            var a = instance(children, "a");
            a.send("hold-fail");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 50)) a.send(m);
            letGo.countDown();
            for (String m : numbered(50, 300)) a.send(m); // before, during and after the restart
            await(() -> STARTED.size() == 301, "all mail");
            // The message that crashed is not redelivered.
            assertEquals(Stream.concat(Stream.of("hold-fail"), numbered(0, 300).stream()).toList(),
                    List.copyOf(STARTED));
            assertEquals(2, children.starts("a"));
            assertEquals(0, children.abandonedMail());
            assertEquals(children.current("a"), a.current());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"ONE_FOR_ALL", "REST_FOR_ONE"})
    void aSiblingStoppedForAGroupRestartKeepsItsMail(Mode mode) throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, mode, 5, children,
                    spec("a", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT),
                    spec("b", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT),
                    spec("t", ActorRuntime.ActorKind.SHARED, Restart.TEMPORARY));
            var b = instance(children, "b");
            b.send("hold");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 20)) b.send(m);
            instance(children, "a").send("fail");
            await(() -> b.current().isEmpty(), "b stopped");
            assertEquals(20, b.heldMail());
            letGo.countDown();
            await(() -> STARTED.size() == 22, "b's mail");
            assertEquals(numbered(0, 20), STARTED.stream().filter(m -> m.startsWith("m")).toList());
            await(() -> children.starts("b") == 2, "the start is counted after the mail is handed over");
            assertTrue(instance(children, "t").ended(), "a TEMPORARY sibling has no successor");
        }
    }

    /**
     * Mail that waits for a reply is never carried to a successor. A supervised
     * host child cannot receive any: a request needs an actor written in Atto.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aRequestToASupervisedHostChildIsRefused() throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, Mode.ONE_FOR_ONE, 5, children,
                    spec("a", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT));
            var a = instance(children, "a");
            ActorRuntime.ActorRef<?> running = a.current().orElseThrow();
            assertFalse(runtime.sourceRequest((ActorRuntime.ActorRef<Object>) running, "ask")
                    .get(5, TimeUnit.SECONDS).ok());
            a.send("m0");
            await(() -> STARTED.size() == 1, "ordinary mail");
            assertEquals(0, a.abandonedMail());
        }
    }

    @Test
    void mailOfAChildThatIsNotReplacedIsCountedAndItsMemoryReturned() throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, Mode.ONE_FOR_ONE, 5, children,
                    spec("a", ActorRuntime.ActorKind.PRIVATE, Restart.TEMPORARY));
            var a = instance(children, "a");
            a.send("hold-fail");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 7)) a.send(m);
            letGo.countDown();
            await(a::ended, "the instance to end");
            assertEquals(7, a.abandonedMail());
            assertEquals(7, children.abandonedMail());
            assertEquals(0, a.heldMail());
            assertThrows(ActorRuntime.ActorTerminatedException.class, () -> a.send("late"));
            await(() -> runtime.privateMemoryBytes() == 0, "every byte returned");
            assertEquals(List.of("hold-fail"), List.copyOf(STARTED));
        }
    }

    @Test
    void aDeliberateStopEndsTheInstance() throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, Mode.ONE_FOR_ONE, 5, children,
                    spec("a", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT));
            var a = instance(children, "a");
            a.send("hold");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 3)) a.send(m);
            Thread stopper = new Thread(() -> a.current().orElseThrow().stop());
            stopper.start();
            await(a::ended, "the instance to end");
            letGo.countDown();
            stopper.join();
            assertEquals(3, a.abandonedMail());
            assertThrows(ActorRuntime.ActorTerminatedException.class, () -> a.send("late"));
        }
    }

    @Test
    void aSupervisorOutOfRestartsReportsTheMailItWasHolding() throws Exception {
        Children children = new Children();
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            var supervisor = supervise(runtime, Mode.ONE_FOR_ONE, 1, children,
                    spec("a", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT),
                    spec("b", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT));
            var a = instance(children, "a");
            instance(children, "b").send("hold");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 4)) instance(children, "b").send(m);
            a.send("fail");
            await(() -> children.starts("a") == 2, "the only restart");
            a.send("fail");
            var b = children.current("b").orElseThrow();
            await(() -> a.ended() && !b.isAlive(), "the budget to run out"); // b must not start another message
            letGo.countDown();
            assertTrue(supervisor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(4, supervisor.terminalFailureNotice().orElseThrow().abandonedMail());
            assertEquals(4, supervisor.abandonedMail());
            assertThrows(ActorRuntime.ActorTerminatedException.class, () -> instance(children, "b").send("late"));
        }
    }

    @Test
    void anActorWithoutASupervisorReportsWhatItDropped() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            ActorRuntime.ActorRef<String> alone = runtime.spawnShared(ActorInstanceMailTest::worker);
            alone.send("hold-fail");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (String m : numbered(0, 5)) alone.send(m);
            letGo.countDown();
            assertTrue(alone.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(5, alone.terminalFailureNotice().orElseThrow().abandonedMail());
        }
    }

    @Test
    void heldMailIsBoundedLikeAMailbox() throws Exception {
        Children children = new Children();
        CountDownLatch cleanupMayFinish = new CountDownLatch(1);
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            supervise(runtime, Mode.ONE_FOR_ONE, 5, children,
                    spec("a", ActorRuntime.ActorKind.SHARED, Restart.PERMANENT));
            var a = instance(children, "a");
            runtime.setActorExitHook(domain -> {
                try {
                    cleanupMayFinish.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            a.send("fail");
            await(() -> a.current().isEmpty(), "the crash");
            int accepted = 0;
            while (a.trySend("m" + accepted)) accepted++;
            assertEquals(POLICY.maxMailboxMessages(), accepted);
            assertEquals(accepted, a.heldMail());
            assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> a.send("one too many"));
            cleanupMayFinish.countDown();
            int all = accepted + 1;
            await(() -> STARTED.size() == all, "the held mail");
            assertEquals(numbered(0, accepted), STARTED.stream().skip(1).toList());
        } finally {
            cleanupMayFinish.countDown();
        }
    }

    /** A send that loses to a stop says TERMINATED, whichever admission step it had reached. */
    @Test
    void aSendRacingAStopFailsAsTerminated() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            for (int round = 0; round < 2_000; round++) {
                ActorRuntime.ActorRef<String> one = runtime.spawnPrivate(ActorInstanceMailTest::worker);
                one.send("fail");
                try {
                    while (true) one.trySend("m");
                } catch (ActorRuntime.ActorTerminatedException terminated) {
                    // the only refusal a stopped actor gives
                }
            }
        }
    }

    /**
     * Several producers, crashes, cancellations from outside, and a supervisor
     * killed in the middle. Every accepted message was started once or was counted.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6}) // from 4 on, a mailbox of two that refills within any gap
    void everyAcceptedMessageStartsOnceOrIsCounted(int seed) throws Exception {
        Children children = new Children();
        AtomicLong accepted = new AtomicLong();
        int producers = 4;
        try (ActorRuntime runtime = new ActorRuntime(POLICY, THREADS)) {
            var kind = seed % 2 == 0 ? ActorRuntime.ActorKind.PRIVATE : ActorRuntime.ActorKind.SHARED;
            var supervisor = supervise(runtime, Mode.ONE_FOR_ONE, 4_096, children,
                    new ChildSpec<>("a", kind, seed < 4 ? POLICY : TINY_MAILBOX, Restart.PERMANENT,
                            ActorInstanceMailTest::worker));
            var a = instance(children, "a");
            List<Thread> threads = new ArrayList<>();
            List<Throwable> unexpected = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int p = 0; p < producers; p++) {
                int producer = p;
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        for (int i = 0; i < 100_000; ) {
                            String fail = (i * 31 + producer * 7 + seed) % 41 == 0 ? " fail" : " ok";
                            if (a.trySend(producer + " " + i + fail)) {
                                accepted.incrementAndGet();
                                i++;
                            } else {
                                Thread.onSpinWait();
                            }
                        }
                    } catch (ActorRuntime.ActorTerminatedException ended) {
                        // the supervisor is gone
                    } catch (Throwable failure) {
                        unexpected.add(failure);
                    }
                }));
            }
            // A stop from outside can land between taking a message and starting it.
            // Two seconds is plenty; a loaded machine may need longer for enough restarts.
            long begin = System.nanoTime();
            while (children.starts("a") < 1_500 && System.nanoTime() - begin
                    < TimeUnit.SECONDS.toNanos(children.starts("a") > 20 ? 2 : 30)) {
                a.current().ifPresent(ActorRuntime.ActorRef::cancel);
                Thread.onSpinWait();
            }
            assertTrue(children.starts("a") > 20, () -> "restarts under load: starts=" + children.starts("a")
                    + " current=" + a.current() + " held=" + a.heldMail() + " ended=" + a.ended()
                    + " supervisor=" + supervisor.failure());
            supervisor.cancel();
            for (Thread thread : threads) thread.join();
            assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(List.of(), unexpected);
            assertTrue(a.ended());
            assertEquals(accepted.get(), STARTED.size() + a.abandonedMail(), "accepted = started + abandoned");
            assertEquals(a.abandonedMail(), supervisor.abandonedMail());
            long[] last = new long[producers];
            java.util.Arrays.fill(last, -1);
            for (String message : STARTED) {
                String[] parts = message.split(" ");
                int producer = Integer.parseInt(parts[0]);
                assertEquals(last[producer] + 1, Long.parseLong(parts[1]), "order from producer " + producer);
                last[producer]++;
            }
            assertEquals(0, runtime.privateMemoryBytes());
            assertFalse(STARTED.isEmpty());
        }
    }
}
