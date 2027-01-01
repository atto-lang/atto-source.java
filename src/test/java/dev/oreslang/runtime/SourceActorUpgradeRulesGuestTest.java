package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Compares a live actor that waits to change its code with the shared rules,
 * {@code upgrade_wait} and {@code upgrade_send} of atto-common-source
 * (atto-spec chapter 27, rules 10 to 13 and 19). LLVM has the same test for
 * the same situations: tests/general_actor_upgrade_rules_v1.mjs.
 */
@Timeout(120)
@Execution(ExecutionMode.CONCURRENT)
final class SourceActorUpgradeRulesGuestTest {
    private static final int SWITCH = 0, WAIT = 1, STAY = 2, CANCEL = 3;
    private static final int ADMIT = 0, FULL = 1, CLOSED = 2;
    /** Where the time is to run out, and a receive that must not end before the runtime has decided. */
    private static final int LIMIT = 300, LONG = 2500;
    private static final Path SHARED = Path.of("src/test/resources");

    private static List<String> published() throws Exception {
        return Files.readAllLines(SHARED.resolve("atto-hot-deploy-v1/upgrade-wait-vectors-v1.txt")).stream()
                .filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
    }

    private static int ask(String question) throws Exception {
        for (String row : published()) {
            int last = row.lastIndexOf(' ');
            if (row.substring(0, last).equals(question)) return Integer.parseInt(row.substring(last + 1));
        }
        throw new AssertionError("no answer for: " + question);
    }

    @Test
    void theRulesCompiledByThisCompilerGiveThePublishedAnswers() throws Exception {
        String program = Files.readString(SHARED.resolve("atto-hot-deploy-v1/deploy_upgrade.atto"))
                + "\n" + Files.readString(SHARED.resolve("atto-hot-deploy/wait-rules.atto"));
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "wait-rules.atto").buildLiteral());
        }
        assertEquals(published(), output.toString(StandardCharsets.UTF_8).lines().toList());
    }

    /** Reports 1000 * version + 1 when a slow receive starts, + 2 when it ends, + 10 + payload for the others. */
    private static String desk(int version, String kind, boolean otherState, boolean readsOld) {
        return """
                define enum Msg as
                  Slow: int = 1, Add: int = 2%s%s
                end
                define %sactor Desk receives Msg as
                  state {
                    let int handled = 0;
                %s
                  }
                  async receive(ActorMail<Msg> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { s.handled = s.handled + 1; });
                    match mail.value over
                      on Msg.Slow(n) -> { self.send(%d001); await sleep(%dms); self.send(%d002); }
                      on Msg.Add(n) -> { self.send(%d010 + n); }
                %s    end
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(readsOld ? ", Old: int = 3" : "", version == 2 ? ", New: int = 4" : "", kind,
                otherState ? "    let int added = 7;" : "", version, LONG, version, version,
                (readsOld ? "      on Msg.Old(n) -> { self.send(V020 + n); }\n" : "").replace("V", "" + version)
                        + (version == 2 ? "      on Msg.New(n) -> { self.send(2030 + n); }\n" : ""));
    }

    private static final Map<String, Integer> TAGS = Map.of("Slow", 1, "Add", 2, "Old", 3, "New", 4);

    private static final class Live implements AutoCloseable {
        final Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        final ActorRuntime.ActorCodeExecutor next;
        final ActorRuntime.ActorRef<Object> ref;

        Live(String v1, String v2) throws Exception {
            context.eval(Source.newBuilder(OresLanguage.ID, v1, "desk-v1.atto").buildLiteral());
            context.eval(Source.newBuilder(OresLanguage.ID, v2, "desk-v2.atto").buildLiteral());
            context.enter();
            try {
                OresContext runtime = OresContext.get(null);
                next = runtime.sourceActorExecutor("desk-v2.atto");
                ref = runtime.actors().spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(),
                        runtime.sourceActorExecutor("desk-v1.atto"), "Desk");
            } finally {
                context.leave();
            }
            ref.ready().get(30, TimeUnit.SECONDS);
        }

        void send(int version, String variant, long payload) {
            ref.send(new NominalEnumValue("desk-v" + version + ".atto", "Msg", variant, TAGS.get(variant), payload));
        }

        long output() throws Exception {
            var step = ref.outputs().next().get(30, TimeUnit.SECONDS);
            assertFalse(step.done(), "the actor ended");
            return (Long) step.value().value();
        }

        List<Long> outputs(int count) throws Exception {
            List<Long> out = new ArrayList<>();
            while (out.size() < count) out.add(output());
            return out;
        }

        @Override public void close() throws Exception {
            try {
                ref.stop();
                assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS), "the actor did not stop");
            } finally {
                context.close(true);
            }
        }
    }

    static List<Arguments> situations() {
        List<Arguments> all = new ArrayList<>();
        for (String kind : List.of("", "serial "))
            for (boolean otherState : new boolean[]{false, true})
                for (int running = 0; running <= (kind.isEmpty() ? 2 : 1); running++)
                    // Old mail stays queued only behind a receive that holds a serial actor.
                    for (int old = 0; old <= (kind.isEmpty() || running == 0 ? 0 : 2); old++)
                        for (boolean late : running == 0 ? new boolean[]{false} : new boolean[]{false, true})
                            for (boolean cancel : new boolean[]{false, true})
                                all.add(Arguments.of(kind, otherState, running, old, late, cancel));
        return all;
    }

    @ParameterizedTest(name = "[{index}] {0}actor, other state {1}, {2} receives, {3} old messages, late {4}, cancel {5}")
    @MethodSource("situations")
    void aWaitingActorDoesWhatTheRulesSay(String kind, boolean otherState, int running, int old,
                                          boolean late, boolean cancel) throws Exception {
        try (Live live = new Live(desk(1, kind, false, true), desk(2, kind, otherState, false))) {
            for (int i = 0; i < running; i++) live.send(1, "Slow", 0);
            for (int i = 0; i < running; i++) assertEquals(1001, live.output(), "a receive did not start");
            for (int i = 0; i < old; i++) live.send(1, "Old", i);

            long from = System.nanoTime();
            var upgrade = ActorUpgrade.source_checkpoint(live.next).drain_deadline(Duration.ofMillis(late ? LIMIT : 30_000))
                    .on_drain_deadline(cancel ? ActorUpgrade.DeadlinePolicy.CANCEL : ActorUpgrade.DeadlinePolicy.ROLL_BACK);
            ActorUpgrade.Result result = live.ref.upgrade(upgrade).get(60, TimeUnit.SECONDS);
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - from);
            live.send(2, "Add", 5);

            // What the actor said tells which code ran, and that no new code ran beside old code.
            boolean ended = running > 0 && took >= LONG - 200;
            int answer = switch (result.outcome()) {
                case ROLLED_BACK_DRAIN_TIMEOUT -> STAY;
                case COMMITTED -> ended ? WAIT : running > 0 && took >= LIMIT ? CANCEL : SWITCH;
                default -> throw new AssertionError(result.toString());
            };
            assertEquals(ask("wait " + old + " " + running + " " + (late ? 5 : 0) + " 5 " + (cancel ? 1 : 0)), answer,
                    result + " after " + took + " ms");
            assertEquals(answer == CANCEL ? old : 0, result.rejectedMail());
            List<Long> expected = new ArrayList<>();
            if (answer == WAIT || answer == STAY) {
                for (int i = 0; i < running; i++) expected.add(1002L);
                for (long i = 0; i < old; i++) expected.add(1020L + i);
            }
            expected.add(answer == STAY ? 1015L : 2015L);
            List<Long> said = live.outputs(expected.size());
            // An ordinary actor that stays may handle the next message while the receives are suspended.
            if (answer == STAY && kind.isEmpty()) {
                said.sort(null);
                expected.sort(null);
            }
            assertEquals(expected, said);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "serial "})
    void aSendToAWaitingActorIsAnsweredByTheRules(String kind) throws Exception {
        try (Live live = new Live(desk(1, kind, false, true), desk(2, kind, true, false))) {
            live.send(1, "Slow", 0);
            assertEquals(1001, live.output());
            var upgrade = live.ref.upgrade(ActorUpgrade.source_checkpoint(live.next).drain_deadline(Duration.ofSeconds(30)));
            Map<String, Integer> answers = new HashMap<>();
            live.send(1, "Add", 1);
            answers.put("1 1", ADMIT);
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> live.send(1, "Old", 1));
            answers.put("1 0", CLOSED);
            assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> live.send(2, "New", 1));
            answers.put("0 1", FULL);
            assertFalse(upgrade.isDone(), "the actor did not wait");
            for (var each : answers.entrySet()) assertEquals(ask("send " + each.getKey()), each.getValue(), each.getKey());
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade.get(60, TimeUnit.SECONDS).outcome());
            live.send(2, "New", 3);
            assertEquals(List.of(1002L, 2011L, 2033L), live.outputs(3));
        }
    }
}
