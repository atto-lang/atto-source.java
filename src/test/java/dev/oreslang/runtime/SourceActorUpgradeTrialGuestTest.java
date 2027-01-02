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
        @Override public void keepsNoState(String type) { told.add(name + " has no memory for it"); }
        @Override public void lostMail(String type, long messages) { told.add(name + " lost mail " + messages); }
        @Override public void reportFailure(String type, Throwable failure, boolean restarts) {
            if (restarts) failed = true;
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

    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    @Test void mailOfAnUnfinishedStepThatTheEarlierCodeCannotReadIsCounted() throws Exception {
        // A host latch holds the sender inside a turn while the receiver must run four turns.
        // Neither actor may have to wait for that same carrier. Configure only this test runtime.
        String affinity = System.getProperty("ores.actor.affinity");
        String workers = System.getProperty("ores.runtime.actor.shared.parallelism");
        try {
            System.setProperty("ores.actor.affinity", "none");
            System.setProperty("ores.runtime.actor.shared.parallelism", "2");
            start(V1, V2.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value == 3", "mail.value == \"3\"")
                    .replace("s.count + mail.value", "s.count + 1"));
        } finally {
            restoreProperty("ores.runtime.actor.shared.parallelism", workers);
            restoreProperty("ores.actor.affinity", affinity);
        }
        assertEquals(2, actors.dispatcherConfig().sharedParallelism());
        assertEquals(5, answer(5L));
        toV2();
        var sent = new java.util.concurrent.CountDownLatch(1);
        var commit = new java.util.concurrent.CountDownLatch(1);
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
        assertEquals(List.of("v2 keeps v1", "v2 keeps nothing", "v2 has no memory for it"), told);
        assertFalse(failed, "no message has failed for it");
        other.stop();
        assertTrue(other.awaitTermination(10, TimeUnit.SECONDS));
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
}
