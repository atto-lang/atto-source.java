package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Atto-spec chapter 27 section 3.5: an actor keeps its earlier code and state until the new code has proven itself. */
@Timeout(60)
final class SourceActorUpgradeTrialGuestTest {
    /** Adds up what it gets, and fails on a 4. */
    private static final String V1 = """
            define serial actor Counter as
              state {
                let int count: 0
              }

              receive(ActorMail<int> mail): void {
                if mail.value == 4 do throw! new Error("v1"); fi
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count));
                return;
              }
            end

            pub routine main(): void { return; }
            """;
    /** Shows that it is another version, and fails on a 3. */
    private static final String V2 = V1.replace("-> s.count)", "-> s.count + 1000)")
            .replace("mail.value == 4 do throw! new Error(\"v1\")", "mail.value == 3 do throw! new Error(\"v2\")");
    /** The same with a field more, and no way back. */
    private static final String V2_MORE = V2.replace("let int count: 0", "let int count: 0\n    let int bonus: 7");

    /** What the runtime tells about the trial. */
    private final List<String> told = new CopyOnWriteArrayList<>();
    private volatile boolean failed;
    /** If set, v2 cannot tell what a failed step did to the state, and it is asked just when the program ends. */
    private volatile CountDownLatch unknownState;
    /** The next incarnation waits for this. */
    private volatile CountDownLatch mayRestart = new CountDownLatch(0);

    private class Code extends AttoDelegatingActorExecutorV1 {
        private final String name;

        Code(String name, ActorRuntime.ActorCodeExecutor code) {
            super(code);
            this.name = name;
        }
        @Override public void trialKeeps(String type, ActorRuntime.ActorCodeExecutor earlier) {
            told.add(name + " keeps " + (earlier == null ? "nothing" : ((Code) earlier).name));
        }
        @Override public void wentBack(String type, ActorRuntime.ActorCodeExecutor earlier, Throwable cause, long lostChanges) {
            told.add(name + " back to " + ((Code) earlier).name + ", lost " + lostChanges);
        }
        @Override public Object committedState(String type, ActorRuntime.ActorOwnedGuestState state) {
            var unknown = unknownState;
            if (unknown == null || !name.equals("v2")) return super.committedState(type, state);
            unknown.countDown();
            try { Thread.sleep(300); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            return null;
        }
        @Override public void keepsNoState(String type) { told.add(name + " has no memory for it"); }
        @Override public void lostMail(String type, long messages) { told.add(name + " lost mail " + messages); }
        @Override public void reportFailure(String type, Throwable failure, boolean restarts) {
            if (restarts) {
                failed = true;
                try { assertTrue(mayRestart.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { throw new AssertionError(stopped); }
            }
            else told.add(name + " ended");
        }
    }

    private Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
    private ActorRuntime actors;
    private ActorRuntime.ActorCodeExecutor v1, v2;
    private ActorRuntime.ActorRef<Object> ref;

    private void start(String first, String second) {
        context.eval(Source.newBuilder(OresLanguage.ID, first, "v1.atto").buildLiteral());
        context.eval(Source.newBuilder(OresLanguage.ID, second, "v2.atto").buildLiteral());
        context.enter();
        try {
            OresContext runtime = OresContext.get(null);
            actors = runtime.actors();
            v1 = runtime.sourceActorExecutor("v1.atto");
            v2 = runtime.sourceActorExecutor("v2.atto");
        } finally {
            context.leave();
        }
        ref = actors.spawnProgramActor(ActorRuntime.ActorKind.SHARED, new Code("v1", v1), "Counter", List.of(), Map.of());
    }

    @AfterEach void stop() throws Exception {
        try {
            if (ref != null) {
                ref.stop();
                assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "actor stopped");
            }
        } finally {
            context.close(true);
        }
    }

    private long answer(Object message) throws Exception {
        ref.send(message);
        var answer = ref.outputs().next();
        try { answer.get(10, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException silent) { throw new AssertionError("no answer; " + told, silent); }
        var step = answer.get(1, TimeUnit.SECONDS);
        assertFalse(step.done(), "the actor has ended");
        return (long) step.value().value();
    }

    private void fail(Object message) { for (int i = 0; i < 4; i++) ref.send(message); }

    private ActorUpgrade.Result upgrade(ActorUpgrade<Object> how) throws Exception {
        return ref.upgrade(how).get(10, TimeUnit.SECONDS);
    }
    private ActorUpgrade<Object> toV1() { return ActorUpgrade.source_checkpoint(new Code("v1", v1)); }
    private void toV2() throws Exception {
        assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ActorUpgrade.source_checkpoint(new Code("v2", v2))).outcome());
    }

    private void awaitTold(String line) throws Exception {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10); !told.contains(line); Thread.sleep(5))
            assertTrue(System.nanoTime() < end, () -> "missing: " + line + " in " + told);
    }

    private void ends() throws Exception {
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "the actor ends");
        assertTrue(told.getLast().endsWith(" ended"), told::toString);
    }

    @Test void codeThatFailsForGoodGivesTheActorBack() throws Exception {
        start(V1, V2);
        assertEquals(5, answer(5L));
        toV2();
        fail(3L);
        assertEquals(6, answer(1L), "v1, with the state from before the upgrade");
        assertEquals(List.of("v2 keeps v1", "v1 keeps nothing", "v2 back to v1, lost 0"), told);
        // That was no upgrade, so nothing is on trial any more.
        fail(4L);
        ends();
    }

    @Test void whatTheNewCodeHasDoneIsCarriedBack() throws Exception {
        start(V1, V2);
        actors.upgradeTrial(3, Duration.ZERO);
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        fail(3L);
        assertEquals(8, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v1 keeps v1", "v2 back to v1, lost 0"), told);
        assertEquals(9, answer(1L));
        assertEquals(10, answer(1L));
        awaitTold("v1 keeps nothing");
    }

    @Test void withoutAWayBackTheKeptStateIsUsedAndTheLossReported() throws Exception {
        start(V1, V2_MORE);
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        assertEquals(1008, answer(1L));
        fail(3L);
        assertEquals(6, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v1 keeps nothing", "v2 back to v1, lost 2"), told);
    }

    @Test void theEarlierCodeHasOneMoreTryWithItsOwnState() throws Exception {
        start(V1, V2);
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        fail(3L);
        fail(4L); // v1 now fails on the state that v2 has left
        assertEquals(6, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v1 keeps v1", "v2 back to v1, lost 0", "v1 keeps nothing", "v1 back to v1, lost 1"), told);
        fail(4L);
        ends();
    }

    @Test void anOperatorGoesBackExactlyWhileNothingHasChanged() throws Exception {
        start(V1, V2_MORE);
        assertEquals(5, answer(5L));
        toV2();
        ref.send(3L); // a failure changes nothing
        while (!failed) Thread.sleep(5);
        assertEquals(new ActorUpgrade.Result(ActorUpgrade.Outcome.COMMITTED, 3, 0, false, ""), upgrade(toV1()));
        assertEquals(6, answer(1L));
        assertEquals("v1 keeps nothing", told.getLast());
    }

    @Test void anOperatorSaysHowManyChangesMayBeLost() throws Exception {
        start(V1, V2_MORE);
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        assertEquals(1008, answer(1L));
        for (ActorUpgrade<Object> how : List.of(toV1(), toV1().orKeptState(1)))
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, upgrade(how).outcome());
        assertEquals(1009, answer(1L), "it stays on v2");
        var result = upgrade(toV1().orKeptState(3));
        assertEquals(ActorUpgrade.Outcome.COMMITTED, result.outcome());
        assertEquals(3, result.lostChanges());
        assertEquals(6, answer(1L));
    }

    private interface Last { void send() throws Exception; }
    /** The last message for v2. No other version reads it. */
    private Last last = () -> ref.send(1L);

    /** The count is 7 with one change that v1 cannot take back, v2 fails for good, and v3 waits: it reads only text. */
    private OresFuture<ActorUpgrade.Result> v3Waits(String third, boolean migrates) throws Exception {
        start(V1, V2_MORE);
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        mayRestart = new CountDownLatch(1);
        fail(3L);
        last.send();
        context.eval(Source.newBuilder(OresLanguage.ID, third.replace("ActorMail<int>", "ActorMail<String>")
                .replace("mail.value == 3", "mail.value == \"3\"").replace("s.count + mail.value", "s.count + 1"), "v3.atto").buildLiteral());
        context.enter();
        ActorRuntime.ActorCodeExecutor v3;
        try { v3 = OresContext.get(null).sourceActorExecutor("v3.atto"); }
        finally { context.leave(); }
        var result = ref.upgrade(ActorUpgrade.source_checkpoint(migrates ? new Code("v3", v3) : new Code("v3", v3) {
            @Override public ActorRuntime.ActorOwnedGuestState restoreActorState(String type, byte[] bytes, ActorRuntime.ActorContext<Object> actor) {
                throw new IllegalStateException("no way");
            }
        }));
        mayRestart.countDown();
        return result;
    }

    @Test void aVersionThatWaitsComesBeforeTheEarlierOne() throws Exception {
        var result = v3Waits(V2_MORE, true).get(10, TimeUnit.SECONDS);
        assertEquals(new ActorUpgrade.Result(ActorUpgrade.Outcome.COMMITTED, 3, 1, false, ""), result);
        assertEquals(1008, answer("a"), "v3 has what v2 had done");
        assertEquals(List.of("v2 keeps v1", "v3 keeps v1"), told);
        fail("3"); // its restart count began at 0, and the trial goes on
        awaitTold("v3 back to v1, lost 2");
        assertEquals(6, answer(1L));
    }

    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    @Test void mailOfAnUnfinishedStepThatTheWaitingVersionCannotReadIsCounted() throws Exception {
        var sent = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        last = () -> {
            var sender = actors.spawnProgramActor(ActorRuntime.ActorKind.SHARED, new Code("sender", v1) {
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> on) throws Exception {
                    ref.send(1L);
                    sent.countDown();
                    assertTrue(commit.await(10, TimeUnit.SECONDS));
                }
            }, "Counter", List.of(), Map.of());
            sender.send(1L);
            assertTrue(sent.await(10, TimeUnit.SECONDS));
        };
        try {
            var result = onTwoCarriers(() -> v3Waits(V2_MORE, true)).get(10, TimeUnit.SECONDS);
            assertEquals(new ActorUpgrade.Result(ActorUpgrade.Outcome.COMMITTED, 3, 0, false, ""), result);
            assertEquals(1008, answer("a"));
            assertFalse(told.contains("v2 lost mail 1"), "its sender may still fail");
            commit.countDown();
            awaitTold("v2 lost mail 1");
            assertEquals(1009, answer("b"));
        } finally {
            commit.countDown();
        }
    }

    @Test void ifTheStateDoesNotGetThereTheActorGoesBack() throws Exception {
        var result = v3Waits(V2_MORE, false).get(10, TimeUnit.SECONDS);
        assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, result.outcome());
        assertEquals(0, result.rejectedMail());
        var answer = ref.outputs().next().get(10, TimeUnit.SECONDS);
        assertEquals(6L, answer.value().value(), "v1 has read the mail that v3 could not");
        assertEquals(List.of("v2 keeps v1", "v1 keeps nothing", "v2 back to v1, lost 1"), told);
    }

    @Test void ifItsStartFailsTheActorGoesBackFromThere() throws Exception {
        String hook = "receive(ActorMail<int>";
        v3Waits(V2_MORE.replace(hook, "on_start(): void { throw! new Error(\"start\"); }\n\n  " + hook), true).get(10, TimeUnit.SECONDS);
        awaitTold("v3 lost mail 1"); // what only v2 could read
        assertEquals(6, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v3 keeps v1", "v1 keeps nothing", "v3 back to v1, lost 1", "v3 lost mail 1"), told);
    }

    @Test void anotherUpgradeKeepsTheOldestState() throws Exception {
        start(V1, V2);
        assertEquals(5, answer(5L));
        toV2();
        context.eval(Source.newBuilder(OresLanguage.ID, V2_MORE, "v3.atto").buildLiteral());
        context.enter();
        ActorRuntime.ActorCodeExecutor v3;
        try { v3 = OresContext.get(null).sourceActorExecutor("v3.atto"); }
        finally { context.leave(); }
        assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ActorUpgrade.source_checkpoint(new Code("v3", v3))).outcome());
        fail(3L);
        assertEquals(6, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v3 keeps v1", "v1 keeps nothing", "v3 back to v1, lost 0"), told);
    }

    @Test void aStartHookThatFailsGivesTheActorBackToo() throws Exception {
        String hook = "receive(ActorMail<int>";
        start(V1, V2.replace(hook, "on_start(): void { throw! new Error(\"start\"); }\n\n  " + hook));
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        ref.send(3L);
        assertEquals(8, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v1 keeps v1", "v2 back to v1, lost 0"), told);
    }

    /** The same when it fails after a wait. What it wrote before the wait stays, as in a receive. */
    @Test void aStartHookThatFailsAfterAWaitGivesTheActorBackToo() throws Exception {
        String hook = "receive(ActorMail<int>";
        start(V1, V2.replace(hook, "susp on_start(): void { self.handle_state(critical-write |s| -> { s.count = 50; });"
                + " await process.sleep_async(20); throw! new Error(\"start\"); }\n\n  " + hook));
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        ref.send(3L);
        assertEquals(51, answer(1L));
        assertEquals(List.of("v2 keeps v1", "v1 keeps v1", "v2 back to v1, lost 0"), told);
    }

    /** What a start writes after a wait is a change, and an operator hears of it. */
    @Test void aStartHookThatWaitsCanChangeTheState() throws Exception {
        String hook = "receive(ActorMail<int>";
        start(V1, V2_MORE.replace(hook, "susp on_start(): void { await process.sleep_async(20);"
                + " self.handle_state(critical-write |s| -> { s.count = s.count + 10; }); }\n\n  " + hook));
        assertEquals(5, answer(5L));
        toV2();
        ref.send(3L);
        assertEquals(1016, answer(1L), "5, 10 from the start and 1");
        for (int i = 0; i < 3; i++) ref.send(3L);
        assertEquals(6, answer(1L));
        awaitTold("v2 back to v1, lost 4"); // three starts and one message
    }

    @Test void mailThatTheEarlierCodeCannotReadIsCounted() throws Exception {
        start(V1, V2.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value == 3", "mail.value == \"3\"")
                .replace("s.count + mail.value", "s.count + 1"));
        assertEquals(5, answer(5L));
        toV2();
        fail("3");
        ref.send("a");
        ref.send("b");
        awaitTold("v2 lost mail 2");
        assertEquals(6, answer(1L));
    }

    @Test void whatAStartHookHasSentGoesWithItsFailure() throws Exception {
        context.close();
        var printed = new java.io.ByteArrayOutputStream();
        context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).out(printed).build();
        String hook = "receive(ActorMail<int>";
        start(V1, V2.replace(hook, "on_start(): void { val sink = spawn Sink(); sink.send(7); throw! new Error(\"start\"); }\n\n  " + hook)
                + """

                define serial actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); return; }
                end
                """);
        assertEquals(5, answer(5L));
        toV2();
        ref.send(3L);
        assertEquals(6, answer(1L));
        assertEquals(7, answer(1L));
        Thread.sleep(200); // it must not arrive later either
        assertEquals("", printed.toString());
    }

    private static void restoreProperty(String name, String previous) {
        if (previous == null) System.clearProperty(name);
        else System.setProperty(name, previous);
    }

    /**
     * A host latch holds the sender inside a turn while the receiver must run several turns.
     * Neither actor may have to wait for that same carrier. Configures only this test runtime.
     */
    private <T> T onTwoCarriers(java.util.concurrent.Callable<T> started) throws Exception {
        String affinity = System.getProperty("ores.actor.affinity");
        String workers = System.getProperty("ores.runtime.actor.shared.parallelism");
        T result;
        try {
            System.setProperty("ores.actor.affinity", "none");
            System.setProperty("ores.runtime.actor.shared.parallelism", "2");
            result = started.call();
        } finally {
            restoreProperty("ores.runtime.actor.shared.parallelism", workers);
            restoreProperty("ores.actor.affinity", affinity);
        }
        assertEquals(2, actors.dispatcherConfig().sharedParallelism());
        return result;
    }

    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    @Test void mailOfAnUnfinishedStepThatTheEarlierCodeCannotReadIsCounted() throws Exception {
        onTwoCarriers(() -> {
            start(V1, V2.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value == 3", "mail.value == \"3\"")
                    .replace("s.count + mail.value", "s.count + 1"));
            return null;
        });
        assertEquals(5, answer(5L));
        toV2();
        var sent = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var sender = actors.spawnProgramActor(ActorRuntime.ActorKind.SHARED, new Code("sender", v1) {
            @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                    ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> on) throws Exception {
                ref.send("late");
                sent.countDown();
                assertTrue(commit.await(10, TimeUnit.SECONDS));
            }
        }, "Counter", List.of(), Map.of());
        try {
            sender.send(1L);
            assertTrue(sent.await(10, TimeUnit.SECONDS));
            fail("3");
            awaitTold("v2 back to v1, lost 0");
            assertFalse(told.contains("v2 lost mail 1"), "its sender may still fail");
            commit.countDown();
            awaitTold("v2 lost mail 1");
            assertEquals(6, answer(1L));
        } finally {
            commit.countDown();
            sender.stop();
            assertTrue(sender.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test void theTrialEndsAfterReceivesAndTime() throws Exception {
        start(V1, V2);
        actors.upgradeTrial(2, Duration.ofMillis(300));
        assertEquals(5, answer(5L));
        long start = System.nanoTime();
        toV2();
        assertEquals(1006, answer(1L));
        assertEquals(1007, answer(1L));
        awaitTold("v2 keeps nothing"); // without a further message
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(290), "not before its time");
        fail(3L);
        ends();
    }

    @Test void acceptedCodeIsNoLongerOnTrial() throws Exception {
        start(V1, V2);
        assertEquals(5, answer(5L));
        toV2();
        actors.acceptUpgrade(ref);
        assertEquals(List.of("v2 keeps v1", "v2 keeps nothing"), told);
        fail(3L);
        ends();
    }

    /** The kept state is the first thing to go when the actor needs the memory itself. */
    @Test void theKeptStateMakesRoomForTheActor() throws Exception {
        context.close();
        long limit = 16 << 20;
        context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).arguments(OresLanguage.ID, new String[] {
                "--ores-capabilities=STDOUT,ACTOR_SPAWN,SHARED_MEMORY,HOT_CODE_LOAD", "--ores-max-heap-bytes=" + limit}).build();
        String field = "let int count: 0\n    let String text: \"\"", adds = "s.count = s.count + mail.value;";
        start(V1.replace("let int count: 0", field).replace(adds, adds + " s.text = \"" + "x".repeat(50_000) + "\";"),
                V2.replace("let int count: 0", field).replace(adds, adds + " s.text = \"" + "y".repeat(5_000) + "\";"));
        assertEquals(5, answer(5L));
        toV2();
        // Leave enough room to admit the scalar request, but too little to allocate
        // the new 5,000-character field. The pressure must reach the actor heap.
        final int mailboxRoom = 1024;
        OresFuture<Integer> taken = new OresFuture<>();
        IsolatePolicy policy = new IsolatePolicy(java.util.Set.of(IsolatePolicy.Capability.SHARED_MEMORY), limit, 16, Duration.ofSeconds(20), false);
        var other = actors.<String>spawnSharedTrusted(policy, factory -> (mail, on) -> {
            int bytes = Math.toIntExact(limit - actors.actorMemoryBytes() - mailboxRoom);
            while (true) {
                try { on.heap().region(bytes); break; }
                catch (IllegalStateException full) { bytes -= 512; }
            }
            taken.completeFromRuntime(bytes);
        });
        other.send("take");
        taken.get(10, TimeUnit.SECONDS);
        long free = limit - actors.actorMemoryBytes();
        assertTrue(free >= mailboxRoom && free < 5_000, "remaining bytes before send: " + free);
        assertEquals(1006, answer(1L));
        awaitTold("v2 has no memory for it"); // may come after the answer
        assertEquals(List.of("v2 keeps v1", "v2 keeps nothing", "v2 has no memory for it"), told);
        assertFalse(failed, "no message has failed for it");
        other.stop();
        assertTrue(other.awaitTermination(10, TimeUnit.SECONDS));
    }

    /** It goes for another actor too: the oldest first, and only if that is enough (atto-spec chapter 27 rule 26). */
    @Test void keptStatesMakeRoomForAnotherActor() throws Exception {
        context.close();
        long limit = 16 << 20;
        context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).arguments(OresLanguage.ID, new String[] {
                "--ores-capabilities=STDOUT,ACTOR_SPAWN,SHARED_MEMORY,HOT_CODE_LOAD", "--ores-max-heap-bytes=" + limit}).build();
        String field = "let int count: 0\n    let String text: \"\"", adds = "s.count = s.count + mail.value;";
        start(V1.replace("let int count: 0", field).replace(adds, adds + " s.text = \"" + "x".repeat(100_000) + "\";"),
                V2.replace("let int count: 0", field).replace(adds, adds + " s.text = \"\";"));
        var older = ref;
        assertEquals(5, answer(5L));
        assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ActorUpgrade.source_checkpoint(new Code("older", v2))).outcome());
        ref = actors.spawnProgramActor(ActorRuntime.ActorKind.SHARED, new Code("v1", v1), "Counter", List.of(), Map.of());
        var newer = ref;
        try {
            assertEquals(5, answer(5L));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ActorUpgrade.source_checkpoint(new Code("newer", v2))).outcome());
            assertEquals(0, actors.changesOnTrial(older));
            assertEquals(0, actors.changesOnTrial(newer));

            IsolatePolicy policy = new IsolatePolicy(java.util.Set.of(IsolatePolicy.Capability.SHARED_MEMORY), limit, 16, Duration.ofSeconds(20), false);
            OresFuture<String> seen = new OresFuture<>();
            var other = actors.<String>spawnSharedTrusted(policy, factory -> (mail, on) -> {
                // More than both kept states could give, and within its own limit.
                try { on.heap().region(Math.toIntExact(limit - actors.actorMemoryBytes() + 250_000)); seen.completeFromRuntime("too much"); }
                catch (IllegalStateException full) {
                    long both = Math.min(actors.changesOnTrial(older), actors.changesOnTrial(newer));
                    // Now one of them is enough.
                    on.heap().region(Math.toIntExact(limit - actors.actorMemoryBytes() + 50_000));
                    seen.completeFromRuntime("refused with " + both + ", then " + actors.changesOnTrial(older) + " and " + actors.changesOnTrial(newer));
                }
            });
            other.send("take");
            assertEquals("refused with 0, then -1 and 0", seen.get(10, TimeUnit.SECONDS));
            awaitTold("older has no memory for it");
            assertEquals(List.of("older keeps v1", "newer keeps v1", "older keeps nothing", "older has no memory for it"), told);
            assertTrue(actors.actorMemoryBytes() <= limit);
            other.stop();
            assertTrue(other.awaitTermination(10, TimeUnit.SECONDS));
            // The older one is no longer on trial: its code ends it. The newer one still goes back.
            ref = newer;
            fail(3L);
            awaitTold("newer back to v1, lost 0");
            ref = older;
            assertEquals(1006, answer(1L));
            fail(3L);
            ends();
        } finally {
            newer.stop();
            assertTrue(newer.awaitTermination(10, TimeUnit.SECONDS));
            ref = older;
        }
        assertEquals(0, actors.actorMemoryBytes(), "every charge is returned once");
    }

    /** Memory runs short just while actors fail and go back. Each of them goes back or ends, and nothing stays charged. */
    @Test void keptStatesAreTakenWhileActorsGoBack() throws Exception {
        context.close();
        long limit = 16 << 20;
        context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).arguments(OresLanguage.ID, new String[] {
                "--ores-capabilities=STDOUT,ACTOR_SPAWN,SHARED_MEMORY,HOT_CODE_LOAD", "--ores-max-heap-bytes=" + limit}).build();
        String field = "let int count: 0\n    let String text: \"\"", adds = "s.count = s.count + mail.value;";
        start(V1.replace("let int count: 0", field).replace(adds, adds + " s.text = \"" + "x".repeat(50_000) + "\";"),
                V2.replace("let int count: 0", field).replace(adds, adds + " s.text = \"\";"));
        ref.stop();
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
        List<ActorRuntime.ActorRef<Object>> all = new java.util.ArrayList<>();
        for (int i = 0; i < 24; i++) {
            ref = actors.spawnProgramActor(ActorRuntime.ActorKind.SHARED, new Code("old" + i, v1), "Counter", List.of(), Map.of());
            all.add(ref);
            assertEquals(5, answer(5L));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ActorUpgrade.source_checkpoint(new Code("new" + i, v2))).outcome());
        }
        IsolatePolicy policy = new IsolatePolicy(java.util.Set.of(IsolatePolicy.Capability.SHARED_MEMORY), limit, 16, Duration.ofSeconds(20), false);
        OresFuture<Integer> done = new OresFuture<>();
        var other = actors.<String>spawnSharedTrusted(policy, factory -> (mail, on) -> {
            on.heap().region(Math.toIntExact(limit - actors.actorMemoryBytes() - 100_000));
            int got = 0;
            for (long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500); System.nanoTime() < end; Thread.sleep(2)) {
                try { on.heap().region(20_000); got++; }
                catch (IllegalStateException full) { /* nothing is left to take just now */ }
            }
            done.completeFromRuntime(got);
        });
        for (var one : all.subList(0, 23)) { ref = one; fail(3L); }
        other.send("take");
        assertTrue(done.get(20, TimeUnit.SECONDS) > 5, "kept states have made room");
        other.stop();
        assertTrue(other.awaitTermination(10, TimeUnit.SECONDS));
        awaitTold("new23 has no memory for it"); // this one has not failed yet
        ref = all.get(23);
        fail(3L);
        for (int i = 0; i < all.size(); i++) {
            String name = "new" + i;
            for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    told.stream().noneMatch(line -> line.equals(name + " ended") || line.startsWith(name + " back to old")); Thread.sleep(5))
                assertTrue(System.nanoTime() < end, () -> name + " neither went back nor ended: " + told);
            ref = all.get(i);
            if (!told.contains(name + " ended")) assertEquals(6, answer(1L), name);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertTrue(told.contains("new23 ended"), told::toString);
        assertEquals(0, actors.actorMemoryBytes(), "every charge is returned once");
    }

    @Test void withoutATrialNothingIsKept() throws Exception {
        start(V1, V2);
        actors.upgradeTrial(0, Duration.ZERO);
        assertEquals(5, answer(5L));
        toV2();
        fail(3L);
        ends();
        assertEquals(List.of("v2 ended"), told);
    }

    private void endsWithProgram(Object message, long answer, String... lines) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        context.close();
        context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).out(out).build();
        String end = "\nend\n\npub routine", down = "\n  tear_down(): void { stdio.println(\"down\"); }" + end;
        start(V1.replace(end, down), V2.replace(end, down));
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(answer, answer(1L));
        if (message != null) {
            unknownState = new CountDownLatch(1);
            ref.send(message);
            assertTrue(unknownState.await(10, TimeUnit.SECONDS), "the message fails");
        }
        actors.endFailedProgram(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), () -> "still there; " + told + out);
        assertEquals(List.of(lines), out.toString().lines().toList());
    }

    @Test void theProgramEndsDuringTheTrial() throws Exception { endsWithProgram(null, 1006, "down"); }

    @Test void aFailureJustBeforeTheProgramEndsLeavesNoTearDown() throws Exception { endsWithProgram(3L, 1006); }

    /** {@link #V2} with the count under another name, and its own ways to get there and back. */
    private static String renamed(String upgrade, String downgrade) {
        return V2.replace("s.count", "s.total").replace("let int count: 0", "let int total: 0").replace("  receive(", """
                  upgrade from (int count) as |old, s| -> { s.total = UP; }
                  downgrade to (int count) as |cur, s| -> { s.count = DOWN; }

                  receive(""".replace("UP", upgrade).replace("DOWN", downgrade));
    }

    /** HU21: the block runs to its end, and what it computes is wrong. */
    @Test void aWrongMigrationIsTakenBackExactlyAlsoAfterARestart() throws Exception {
        start(V1, renamed("old.count * 0", "cur.total"));
        assertEquals(5, answer(5L));
        toV2();
        ref.send(3L);
        while (!failed) Thread.sleep(5);
        assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(toV1()).outcome());
        assertEquals(6, answer(1L), "the count from before, and not the 0 that the block for the way back would give");
    }

    /** HU23, with a way back that is declared and fails. */
    @Test void aFailingWayBackLeavesTheNewerCodeUnlessEnoughChangesAreNamed() throws Exception {
        start(V1, renamed("old.count", "Integer.div_trunc(cur.total, 0)"));
        assertEquals(5, answer(5L));
        toV2();
        assertEquals(1007, answer(2L));
        assertEquals(1008, answer(1L));
        for (ActorUpgrade<Object> how : List.of(toV1(), toV1().orKeptState(1)))
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, upgrade(how).outcome());
        assertEquals(1009, answer(1L), "it stays on v2 with its state");
        var result = upgrade(toV1().orKeptState(3));
        assertEquals(ActorUpgrade.Outcome.COMMITTED, result.outcome());
        assertEquals(3, result.lostChanges());
        assertEquals(6, answer(1L));
    }

    /** HU25: memory comes back once, whatever ends the trial, and going back is an ordinary migration then. */
    @Test void theMemoryOfTheKeptStateComesBackOnce() throws Exception {
        start(V1, V2_MORE);
        assertEquals(5, answer(5L));
        toV2();
        long onTrial = actors.actorMemoryBytes();
        actors.acceptUpgrade(ref);
        long accepted = actors.actorMemoryBytes();
        assertTrue(accepted < onTrial, accepted + " of " + onTrial);
        actors.acceptUpgrade(ref);
        assertEquals(accepted, actors.actorMemoryBytes(), "only once");
        assertThrows(IllegalArgumentException.class, () -> upgrade(toV1().orKeptState(Long.MAX_VALUE)), "v2 has no way back");
        assertEquals(1006, answer(1L));
    }

    /** HU25, for an actor that ends during its trial. */
    @Test void anActorThatEndsOnTrialLeavesNoMemoryBehind() throws Exception {
        start(V1, V2);
        assertEquals(5, answer(5L));
        toV2();
        ref.stop();
        assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(List.of("v2 keeps v1", "v2 keeps nothing"), told);
        assertEquals(0, actors.actorMemoryBytes());
    }
}
