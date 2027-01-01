package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.SupervisorStrategy.ChildSpec;
import dev.oreslang.runtime.SupervisorStrategy.Children;
import dev.oreslang.runtime.SupervisorStrategy.Mode;
import dev.oreslang.runtime.SupervisorStrategy.Restart;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Real guest receive turns, with Director wiring and message forwarding by a trusted Java host. */
@Timeout(60)
final class TheatreRecoveryTest {
    private static final IsolatePolicy POLICY = IsolatePolicy.developer();

    private static ChildSpec<Object> child(String name, OresContext language, String file, String type) {
        var executor = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit(file);
        return ChildSpec.source(name, ActorRuntime.ActorKind.SHARED, POLICY, Restart.PERMANENT, executor, type);
    }

    private static Object next(ActorRuntime.ActorRef<Object> actor) throws Exception {
        return actor.outputs().next().get(5, TimeUnit.SECONDS).value().value();
    }

    private static Object request(ActorRuntime.ActorRef<Object> actor, Object message) throws Exception {
        actor.send(message);
        return next(actor);
    }

    private static ActorRuntime.ActorRef<Object> current(Children children, String name) throws Exception {
        var actor = replacement(children, name, null);
        actor.ready().get(5, TimeUnit.SECONDS);
        return actor;
    }

    private static ActorRuntime.ActorRef<Object> replacement(Children children, String name,
                                                             ActorRuntime.ActorRef<?> old) {
        long started = System.nanoTime();
        while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5)) {
            var candidate = children.current(name, Object.class).orElse(null);
            if (candidate != null && candidate != old) {
                return candidate;
            }
            Thread.yield();
        }
        throw new AssertionError("no fresh incarnation for " + name);
    }

    private static void report(String name, long[] ns) {
        Arrays.sort(ns);
        System.out.printf("THEATRE java %s n=%d p50_ns=%d p95_ns=%d p99_ns=%d max_ns=%d%n",
                name, ns.length, ns[(ns.length - 1) / 2], ns[(ns.length * 95 - 1) / 100],
                ns[(ns.length * 99 - 1) / 100], ns[ns.length - 1]);
    }

    @Test
    void repeatedCrashToFirstUsefulReplies() throws Exception {
        // Same three ordered counters and workload as supervisor_retirement_tests:bench/0.
        // Timings include host discovery, message boundaries and reply validation.
        boolean sustained = Boolean.getBoolean("theatre.sustained");
        int warmup = sustained ? 1000 : 50;
        int samples = sustained ? 3000 : 500;
        long[] recovery = new long[samples];
        long[] healthy = new long[samples];
        long[] neighbor = new long[samples];
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            context.eval(DirectorInventoryTest.counterSource("probe.atto", 1));
            context.enter();
            OresContext language;
            try {
                language = OresContext.get(null);
            } finally {
                context.leave();
            }
            var children = new Children();
            var root = language.actors().spawnShared(SupervisorStrategy.supervisor(Mode.REST_FOR_ONE,
                    warmup + samples, Duration.ofMinutes(1), List.of(
                            child("a", language, "probe.atto", "Counter"),
                            child("b", language, "probe.atto", "Counter"),
                            child("c", language, "probe.atto", "Counter")), children));
            root.ready().get(5, TimeUnit.SECONDS);
            var a = current(children, "a");
            var b = current(children, "b");
            var c = current(children, "c");
            if (sustained) {
                // C will be replaced on the very first crash. Every new C must
                // still start at zero despite the long-lived state of this one.
                for (int i = 1; i <= 20_000; i++) assertEquals((long) i, request(c, 1L));
                long[] steady = new long[80_000];
                for (int i = 0; i < steady.length; i++) {
                    long start = System.nanoTime();
                    assertEquals(20_001L + i, request(c, 1L));
                    steady[i] = System.nanoTime() - start;
                }
                report("steady", steady);
            }
            for (int i = 0; i < warmup + samples; i++) {
                long start = System.nanoTime();
                assertEquals(2L * i + 1, request(a, 1L));
                long healthyNs = System.nanoTime() - start;
                start = System.nanoTime();
                b.send(0L);
                assertEquals(2L * i + 2, request(a, 1L));
                long neighborNs = System.nanoTime() - start;
                var newB = replacement(children, "b", b);
                assertTrue(b.awaitTermination(0, TimeUnit.NANOSECONDS));
                assertTrue(c.awaitTermination(0, TimeUnit.NANOSECONDS));
                var newC = replacement(children, "c", c);
                assertEquals(1L, request(newB, 1L));
                assertEquals(1L, request(newC, 1L));
                long recoveryNs = System.nanoTime() - start;
                assertSame(a, children.current("a").orElseThrow());
                assertEquals(i + 1, children.restartEvents());
                b = newB;
                c = newC;
                if (i >= warmup) {
                    healthy[i - warmup] = healthyNs;
                    neighbor[i - warmup] = neighborNs;
                    recovery[i - warmup] = recoveryNs;
                }
            }
            root.cancel();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
        }
        report("healthy", healthy);
        report("neighbor", neighbor);
        report("recovery", recovery);
    }

    @Test
    void upgradedWorkerRestartsWithoutInheritingSubscriptionsOrReplayingOldMail() throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            context.eval(DirectorInventoryTest.counterSource("v1.atto", 1));
            context.eval(DirectorInventoryTest.counterSource("v2.atto", 10));
            String subscriber = Files.readString(Path.of("src/test/resources/theatre/recovery-subscriber.atto"));
            context.eval(Source.newBuilder(OresLanguage.ID, subscriber, "subscriber.atto").buildLiteral());
            context.enter();
            OresContext language;
            try {
                language = OresContext.get(null);
            } finally {
                context.leave();
            }
            var runtime = language.actors();
            var group = language.actorPubSub().group("payments");
            var topic = group.topic("payment.completed", "reliable", 1);
            var children = new Children();
            var root = runtime.spawnShared(SupervisorStrategy.supervisor(Mode.REST_FOR_ONE, 1,
                    Duration.ofMinutes(1), List.of(
                            child("ingress", language, "v1.atto", "Counter"),
                            child("worker", language, "v1.atto", "Counter"),
                            child("sink", language, "subscriber.atto", "Subscriber")), children));
            root.ready().get(5, TimeUnit.SECONDS);
            var ingress = current(children, "ingress");
            var worker = current(children, "worker");
            var sink = current(children, "sink");
            group.join(sink);
            assertEquals("ready-1", request(sink, "ready-1"));
            assertEquals(2L, request(worker, request(ingress, 2L)));
            var candidate = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("v2.atto");
            assertEquals(ActorUpgrade.Outcome.COMMITTED,
                    worker.upgrade(ActorUpgrade.source_checkpoint(candidate)).get(5, TimeUnit.SECONDS).outcome());
            var before = request(worker, 3L);
            assertEquals(32L, before, "upgrade keeps state and changes behavior");
            topic.publish("receipt-" + before).get(5, TimeUnit.SECONDS);
            assertEquals("receipt-32", next(sink));

            // Suspend the old guest in subscription.next() and keep a separate
            // host resource outstanding. Neither receipt substitutes for the other.
            assertEquals("waiting", request(sink, "waiting"));
            var pin = runtime.registerHostPhysicalResource(sink, ActorPhysicalRetirementRegistry.Kind.NATIVE_IO);
            try {
                worker.send(0L); // division by zero inside the upgraded guest
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
                assertTrue(worker.terminalFailureNotice().isPresent());
                long started = System.nanoTime();
                while (runtime.supervisionStatsFor(root).acknowledged() == 0) {
                    assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "no failure ACK");
                    Thread.sleep(1);
                }
                assertFalse(sink.awaitTermination(0, TimeUnit.SECONDS));
                assertTrue(children.current("worker").isEmpty());
                assertEquals(3L, request(ingress, 1L), "earlier stage stays live");
            } finally {
                runtime.settleHostPhysicalResource(sink, pin, null);
            }
            assertTrue(sink.awaitTermination(5, TimeUnit.SECONDS));
            var fresh = current(children, "worker");
            var freshSink = current(children, "sink");
            assertSame(ingress, current(children, "ingress"));
            assertNotEquals(worker.id(), fresh.id());
            assertNotEquals(sink.id(), freshSink.id());
            for (var ref : List.of(ingress, worker, sink, fresh, freshSink)) {
                assertEquals(4, ref.id().value().version());
                assertEquals(2, ref.id().value().variant());
            }
            assertThrows(RuntimeException.class, () -> worker.send(1L));
            assertEquals(0, group.memberCount(), "restart cannot transfer group authority");
            group.join(freshSink);
            topic.publish("before-subscribe").get(5, TimeUnit.SECONDS);
            assertEquals("ready-2", request(freshSink, "ready-2"));
            var after = request(fresh, request(ingress, 1L));
            assertEquals(40L, after, "fresh state, committed v2 code");
            topic.publish("receipt-" + after).get(5, TimeUnit.SECONDS);
            assertEquals("receipt-40", next(freshSink));
            assertEquals(1, children.restartEvents());
            root.cancel();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(freshSink.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, group.memberCount());
            group.close();
        }
    }
}
