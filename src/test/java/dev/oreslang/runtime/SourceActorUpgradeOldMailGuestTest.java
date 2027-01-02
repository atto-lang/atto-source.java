package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.ActorUpgrade.Outcome;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec ch. 27 rule 19 for compiled actors (atto-cbc21 HU09, HU18, HU20): each
 * queued message is compared by its declared type, and an enum message by its
 * own variant.
 */
@Timeout(120)
final class SourceActorUpgradeOldMailGuestTest {
    /** Reports 1000 * version + 100 * variant + payload for every message. */
    private static String desk(int version, String cases, String arms) {
        return """
                define enum Msg as
                  %s
                end

                define serial actor Desk receives Msg as
                  state { let int handled = 0; }
                  receive(ActorMail<Msg> mail): void {
                    self.handle_state(critical-write |s| -> { s.handled = s.handled + 1; });
                    match mail.value over
                %s
                    end
                    return;
                  }
                end

                pub routine main(): void { return; }
                """.formatted(cases, arms.replace("V", String.valueOf(version)));
    }

    private static final String V1 = desk(1, "Add: int = 1, Drop: int = 2, Close = 3",
            """
                      on Msg.Add(n) -> { self.send(V100 + n); }
                      on Msg.Drop(n) -> { self.send(V200 + n); }
                      on Msg.Close -> { self.send(V300); }""");
    /** Drop is gone, Hold is new, and Add and Close stand elsewhere. */
    private static final String V2 = desk(2, "Hold: int = 1, Close = 2, Add: int = 3",
            """
                      on Msg.Add(n) -> { self.send(V100 + n); }
                      on Msg.Hold(n) -> { self.send(V400 + n); }
                      on Msg.Close -> { self.send(V300); }""");
    /** Add has another payload. */
    private static final String V2_RETYPED = desk(2, "Add: String = 1, Drop: int = 2, Close = 3",
            """
                      on Msg.Add(n) -> { self.send(V500); }
                      on Msg.Drop(n) -> { self.send(V200 + n); }
                      on Msg.Close -> { self.send(V300); }""");

    private static NominalEnumValue msg(int version, String variant, int tag, Object payload) {
        return new NominalEnumValue("desk-v" + version + ".atto", "Msg", variant, tag, payload);
    }

    /** v1 whose "first" message holds the turn, so that the rest queues up behind it. */
    private static final class Held extends AttoDelegatingActorExecutorV1 {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Held(ActorRuntime.ActorCodeExecutor delegate) { super(delegate); }

        @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                           ActorRuntime.ActorInboxMail<Object> mail,
                                           ActorRuntime.ActorContext<Object> context) throws Exception {
            if (entered.getCount() > 0) {
                entered.countDown();
                assertTrue(release.await(30, TimeUnit.SECONDS));
            }
            super.receiveActor(type, state, mail, context);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        final ActorRuntime.ActorCodeExecutor v2;
        final Held v1;
        final ActorRuntime.ActorRef<Object> ref;

        Fixture(String v1Source, String v2Source, Object first) throws Exception {
            context.eval(Source.newBuilder(OresLanguage.ID, v1Source, "desk-v1.atto").buildLiteral());
            context.eval(Source.newBuilder(OresLanguage.ID, v2Source, "desk-v2.atto").buildLiteral());
            context.enter();
            try {
                OresContext runtime = OresContext.get(null);
                v1 = new Held(runtime.sourceActorExecutor("desk-v1.atto"));
                v2 = runtime.sourceActorExecutor("desk-v2.atto");
                ref = runtime.actors().spawnCodeActor(
                        ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), v1, "Desk");
            } finally {
                context.leave();
            }
            ref.ready().get(10, TimeUnit.SECONDS);
            ref.send(first);
            assertTrue(v1.entered.await(10, TimeUnit.SECONDS));
        }

        List<Long> outputs(int count) throws Exception {
            List<Long> out = new java.util.ArrayList<>();
            for (int i = 0; i < count; i++) {
                var step = ref.outputs().next().get(10, TimeUnit.SECONDS);
                assertFalse(step.done(), () -> "actor ended after " + out);
                out.add((Long) step.value().value());
            }
            return out;
        }

        @Override public void close() throws Exception {
            try {
                v1.release.countDown();
                ref.stop();
                assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "actor stopped");
            } finally {
                context.close(true);
            }
        }
    }

    private static void assertClosed(ActorRuntime.ActorRef<Object> ref, Object message) {
        assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(message));
    }

    @Test
    void anUnchangedVariantKeepsItsMeaningAtItsNewPosition() throws Exception {
        try (Fixture f = new Fixture(V1, V2, msg(1, "Add", 1, 1L))) {
            f.ref.send(msg(1, "Add", 1, 2L));
            f.ref.send(msg(1, "Drop", 2, 3L));
            f.ref.send(msg(1, "Add", 1, 4L));
            f.ref.send(msg(1, "Close", 3, null));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));

            assertClosed(f.ref, msg(1, "Drop", 2, 5L));
            assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> f.ref.send(msg(2, "Hold", 1, 6L)));
            f.ref.send(msg(1, "Add", 1, 7L));
            f.ref.send(msg(2, "Add", 3, 8L));
            f.v1.release.countDown();

            ActorUpgrade.Result result = upgrade.get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome(), result::toString);
            assertEquals(0, result.rejectedMail());
            assertEquals(List.of(1101L, 1102L, 1203L, 2104L, 2300L, 2107L, 2108L), f.outputs(7));

            // Senders of the old version may still be running.
            f.ref.send(msg(1, "Add", 1, 9L));
            f.ref.send(msg(2, "Hold", 1, 10L));
            assertClosed(f.ref, msg(1, "Drop", 2, 11L));
            assertEquals(List.of(2109L, 2410L), f.outputs(2));
        }
    }

    @Test
    void aVariantWithAnotherPayloadIsOldMail() throws Exception {
        try (Fixture f = new Fixture(V1, V2_RETYPED, msg(1, "Add", 1, 1L))) {
            f.ref.send(msg(1, "Drop", 2, 2L));
            f.ref.send(msg(1, "Add", 1, 3L));
            f.ref.send(msg(1, "Drop", 2, 4L));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            assertClosed(f.ref, msg(1, "Add", 1, 5L));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            f.ref.send(msg(2, "Add", 1, "text"));
            assertEquals(List.of(1101L, 1202L, 1103L, 2204L, 2500L), f.outputs(5));
        }
    }

    /** An upgrade that leaves the enum alone must still deliver its queued values to the new unit. */
    @Test
    void anUnchangedEnumIsReadByTheNewCode() throws Exception {
        try (Fixture f = new Fixture(V1, V1.replace("1100 + n", "2100 + n"), msg(1, "Add", 1, 1L))) {
            f.ref.send(msg(1, "Add", 1, 2L));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            f.ref.send(msg(1, "Add", 1, 3L));
            assertEquals(List.of(1101L, 2102L, 2103L), f.outputs(3));
        }
    }

    @Test
    void anExpiredDeadlineKeepsV1AndItsMail() throws Exception {
        try (Fixture f = new Fixture(V1, V2, msg(1, "Add", 1, 1L))) {
            f.ref.send(msg(1, "Drop", 2, 2L));
            f.ref.send(msg(1, "Add", 1, 3L));
            ActorUpgrade.Result result = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2)
                    .drain_deadline(Duration.ofMillis(100))).get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, result.outcome());
            f.ref.send(msg(1, "Drop", 2, 4L));
            f.v1.release.countDown();
            assertEquals(List.of(1101L, 1202L, 1103L, 1204L), f.outputs(4));
        }
    }

    private static String clerk(int version, String note) {
        return """
                define serial actor Desk as
                  state { let int handled = 0; }
                  receive(ActorMail<record{id: int, note: record{%s}}> mail): void {
                    self.send(%d000 + mail.value.id);
                    return;
                  }
                end

                pub routine main(): void { return; }
                """.formatted(note, version);
    }

    private static Map<String, Object> order(long id, Map<String, Object> note) {
        return Map.of("id", id, "note", note);
    }

    /** HU18: the type names stay the same, but a type inside the message changes. */
    @Test
    void aChangedNestedTypeMakesEveryQueuedMessageOld() throws Exception {
        try (Fixture f = new Fixture(clerk(1, "text: String"), clerk(2, "text: int"),
                order(1, Map.of("text", "a")))) {
            f.ref.send(order(2, Map.of("text", "b")));
            f.ref.send(order(3, Map.of("text", "c")));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            assertClosed(f.ref, order(4, Map.of("text", "d")));
            assertThrows(ActorRuntime.ActorMailboxFullException.class,
                    () -> f.ref.send(order(5, Map.of("text", 5L))));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertClosed(f.ref, order(6, Map.of("text", "e")));
            f.ref.send(order(7, Map.of("text", 7L)));
            assertEquals(List.of(1001L, 1002L, 1003L, 2007L), f.outputs(4));
        }
    }

    /** An unchanged nested type needs no waiting, whatever else the version changes. */
    @Test
    void anUnchangedNestedTypeGoesToTheNewCode() throws Exception {
        try (Fixture f = new Fixture(clerk(1, "text: String"), clerk(2, "text: String"),
                order(1, Map.of("text", "a")))) {
            f.ref.send(order(2, Map.of("text", "b")));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(List.of(1001L, 2002L), f.outputs(2));
        }
    }

    /** A queued i32 is no i64, although both are whole numbers at run time. */
    @Test
    void anotherScalarTypeIsOldMail() throws Exception {
        String v1 = clerk(1, "text: i32"), v2 = clerk(2, "text: i64");
        try (Fixture f = new Fixture(v1, v2, order(1, Map.of("text", 1L)))) {
            f.ref.send(order(2, Map.of("text", 2L)));
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            f.ref.send(order(3, Map.of("text", 3L)));
            assertEquals(List.of(1001L, 1002L, 2003L), f.outputs(3));
        }
    }

    /** A restart runs the upgraded code, so it must keep refusing and translating mail as before. */
    @Test
    void aRestartAfterTheUpgradeStillReadsOnlyItsOwnMessages() throws Exception {
        try (Fixture f = new Fixture(V1, V2, msg(1, "Add", 1, 1L))) {
            f.context.enter();
            ActorRuntime runtime = OresContext.get(null).actors();
            f.context.leave();
            f.v1.release.countDown(); // a blocked turn can hold up others on a small machine
            var crashing = new AttoDelegatingActorExecutorV1(f.v2) {
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                                   ActorRuntime.ActorInboxMail<Object> mail,
                                                   ActorRuntime.ActorContext<Object> context) throws Exception {
                    if (((NominalEnumValue) mail.value()).variant().equals("Hold")) throw new IllegalStateException("crash");
                    super.receiveActor(type, state, mail, context);
                }
            };
            var children = new SupervisorStrategy.Children();
            var root = runtime.spawnShared(IsolatePolicy.developer(), SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 3, Duration.ofMinutes(1),
                    List.of(SupervisorStrategy.ChildSpec.source("desk", ActorRuntime.ActorKind.SHARED,
                            IsolatePolicy.developer(), SupervisorStrategy.Restart.PERMANENT, f.v1.delegate, "Desk")),
                    children));
            root.ready().get(10, TimeUnit.SECONDS);
            try {
                var first = children.current("desk", Object.class).orElseThrow();
                assertEquals(Outcome.COMMITTED, first.upgrade(ActorUpgrade.source_checkpoint(crashing))
                        .get(10, TimeUnit.SECONDS).outcome());
                first.send(msg(2, "Hold", 1, 1L));
                ActorRuntime.ActorRef<Object> second = first;
                for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10); second == first; Thread.sleep(2)) {
                    assertTrue(System.nanoTime() < end, "no restart");
                    second = children.current("desk", Object.class).filter(ActorRuntime.ActorRef::isAlive).orElse(first);
                }
                assertClosed(second, msg(1, "Drop", 2, 2L));
                second.send(msg(1, "Add", 1, 3L));
                assertEquals(2103L, second.outputs().next().get(10, TimeUnit.SECONDS).value().value());
            } finally {
                root.stop();
                assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    /** Runs {@code delegate}, except that one variant crashes the actor. */
    private static ActorRuntime.ActorCodeExecutor crashingOn(String variant, ActorRuntime.ActorCodeExecutor delegate) {
        return new AttoDelegatingActorExecutorV1(delegate) {
            @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                               ActorRuntime.ActorInboxMail<Object> mail,
                                               ActorRuntime.ActorContext<Object> context) throws Exception {
                if (((NominalEnumValue) mail.value()).variant().equals(variant)) throw new IllegalStateException("crash");
                super.receiveActor(type, state, mail, context);
            }
        };
    }

    private static SupervisorStrategy.ChildSpec<Object> desk(ActorRuntime.ActorCodeExecutor code) {
        return SupervisorStrategy.ChildSpec.source("desk", ActorRuntime.ActorKind.SHARED,
                IsolatePolicy.developer(), SupervisorStrategy.Restart.PERMANENT, code, "Desk");
    }

    private static ActorRuntime.ActorRef<Object> awaitNext(SupervisorStrategy.Children children,
                                                           ActorRuntime.ActorRef<Object> old) throws Exception {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20); ; Thread.sleep(2)) {
            var now = children.current("desk", Object.class);
            if (now.isPresent() && now.get() != old) return now.get();
            assertTrue(System.nanoTime() < end, "no restart");
        }
    }

    /** The mailbox between two incarnations refuses what the next one cannot read. */
    @Test
    void mailSentDuringARestartMustBeReadableByTheUpgradedCode() throws Exception {
        try (Fixture f = new Fixture(V1, V2, msg(1, "Add", 1, 1L))) {
            f.context.enter();
            ActorRuntime runtime = OresContext.get(null).actors();
            f.context.leave();
            f.v1.release.countDown(); // a blocked turn can hold up others on a small machine
            var busy = new CountDownLatch(1);
            var letGo = new CountDownLatch(1);
            // A stopped actor is not replaced before its last turn ends, so this turn keeps the restart open.
            var v2 = new AttoDelegatingActorExecutorV1(f.v2) {
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                                   ActorRuntime.ActorInboxMail<Object> mail,
                                                   ActorRuntime.ActorContext<Object> context) throws Exception {
                    if (!((NominalEnumValue) mail.value()).variant().equals("Hold")) {
                        super.receiveActor(type, state, mail, context);
                        return;
                    }
                    busy.countDown();
                    for (boolean done = false; !done; ) {
                        try { done = letGo.await(30, TimeUnit.SECONDS); } catch (InterruptedException stopping) { }
                    }
                }
            };
            var children = new SupervisorStrategy.Children();
            var root = runtime.spawnShared(IsolatePolicy.developer(), SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 3, Duration.ofMinutes(1),
                    List.of(desk(f.v1.delegate)), children, Duration.ofSeconds(60)));
            root.ready().get(10, TimeUnit.SECONDS);
            try {
                var first = children.current("desk", Object.class).orElseThrow();
                var desk = children.instance("desk", Object.class).orElseThrow();
                assertEquals(Outcome.COMMITTED, first.upgrade(ActorUpgrade.source_checkpoint(v2))
                        .get(10, TimeUnit.SECONDS).outcome());
                desk.send(msg(2, "Hold", 1, 1L));
                assertTrue(busy.await(10, TimeUnit.SECONDS));
                first.cancel(); // unlike stop(), does not wait for that turn
                assertTrue(desk.current().isEmpty(), "the stopped actor takes no more mail");
                assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> desk.send(msg(1, "Drop", 2, 2L)));
                desk.send(msg(1, "Add", 1, 3L));
                assertTrue(desk.current().isEmpty(), "both were sent between two incarnations");
                assertEquals(1, desk.heldMail());
                letGo.countDown();
                assertEquals(2103L, awaitNext(children, first).outputs().next().get(10, TimeUnit.SECONDS).value().value());
                assertEquals(0, desk.abandonedMail());
            } finally {
                letGo.countDown();
                root.stop();
                assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    /** CANCEL can leave old mail in the queue. A crash before it is judged does not give it to the new code. */
    @Test
    void oldMailLeftByACancelledDrainDoesNotReachTheRestartedActor() throws Exception {
        try (Fixture f = new Fixture(V1, V2, msg(1, "Add", 1, 1L))) {
            f.context.enter();
            ActorRuntime runtime = OresContext.get(null).actors();
            f.context.leave();
            f.v1.release.countDown(); // a blocked turn can hold up others on a small machine
            var busy = new CountDownLatch(1);
            // v1 stays in its first turn until the missed deadline cancels the Future that it owns.
            var v1 = new AttoDelegatingActorExecutorV1(f.v1.delegate) {
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                                   ActorRuntime.ActorInboxMail<Object> mail,
                                                   ActorRuntime.ActorContext<Object> context) throws Exception {
                    var owned = context.runtime().ownCurrentActorFuture(new OresFuture<Object>());
                    busy.countDown();
                    for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); !owned.isCancelled(); Thread.sleep(2)) {
                        assertTrue(System.nanoTime() < end, "the drain was not cancelled");
                    }
                    super.receiveActor(type, state, mail, context);
                }
            };
            var children = new SupervisorStrategy.Children();
            var root = runtime.spawnShared(IsolatePolicy.developer(), SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 3, Duration.ofMinutes(1), List.of(desk(v1)), children));
            root.ready().get(10, TimeUnit.SECONDS);
            try {
                var first = children.current("desk", Object.class).orElseThrow();
                first.send(msg(1, "Add", 1, 1L));
                assertTrue(busy.await(10, TimeUnit.SECONDS));
                first.send(msg(1, "Close", 3, null)); // crashes v2, with the rest still in the queue
                first.send(msg(1, "Drop", 2, 2L));
                first.send(msg(1, "Add", 1, 3L));
                var upgrade = first.upgrade(ActorUpgrade.source_checkpoint(crashingOn("Close", f.v2))
                        .drain_deadline(Duration.ofSeconds(2))
                        .on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL));
                var second = awaitNext(children, first);
                assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
                assertEquals(2103L, second.outputs().next().get(10, TimeUnit.SECONDS).value().value());
                assertTrue(second.isAlive(), "the old message crashed the new code");
                assertEquals(1, children.instance("desk", Object.class).orElseThrow().abandonedMail());
            } finally {
                root.stop();
                assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }
}
