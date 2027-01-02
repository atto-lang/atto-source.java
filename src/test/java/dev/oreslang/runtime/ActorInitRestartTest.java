package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ActorInitRestartTest {
    @Test void namedStartupReplaysBeforeRestoringCommittedState(@TempDir Path temporary) throws Exception {
        String source = """
                define actor Counter as
                  config { int marker; }
                  init { int seed; }
                  state { let int total; }
                  on_start(): void {
                    const data = self.take_init();
                    self.handle_state(critical-write |s| -> { s.total = data.seed; });
                    stdio.println(data.seed + self.config.marker);
                  }
                  receive(ActorMail<int> mail): void {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.total = s.total + n; });
                    if n == 100 do throw! new Error("discard me"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.total));
                  }
                end
                fnc mark(int n): int { stdio.println(n + 1); return n; }
                pub fnc main(): int {
                  let int seed = 40;
                  val c = spawn Counter() with { supervisor = workers; config { marker = seed; } init { seed = mark(seed); } };
                  set seed <- 99;
                  c.send(4); c.send(100); c.send(2); c.send(3);
                  return 0;
                }
                """;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var file = Files.writeString(temporary.resolve("main.atto"), source);
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals(List.of("41", "80", "44", "80", "46", "49"),
                out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
    }

    @Test void supervisorRestoresCommittedStepsThroughTheSameInstance() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            try (var in = getClass().getResourceAsStream("/actor-init/restart.atto")) {
                String source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                context.eval(Source.newBuilder(OresLanguage.ID, source, "restart.atto").buildLiteral());
            }
            context.enter();
            OresContext language;
            try { language = OresContext.get(null); }
            finally { context.leave(); }
            var executor = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("restart.atto");
            long baseline = language.actors().actorMemoryBytes();
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var data = new HashMap<>(Map.of("seed", 40L));
            var spec = SupervisorStrategy.ChildSpec.source("worker", ActorRuntime.ActorKind.SHARED,
                    policy, SupervisorStrategy.Restart.PERMANENT, executor, "Counter", data);
            data.put("seed", 99L);
            var root = language.actors().spawnShared(policy, SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 32, Duration.ofMinutes(1), List.of(spec), children));
            root.ready().get(5, TimeUnit.SECONDS);
            var worker = children.current("worker", Object.class).orElseThrow();
            var address = children.instance("worker", Object.class).orElseThrow();
            address.send(4L);
            assertEquals(44L, worker.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            for (int restart = 0; restart < 16; restart++) {
                var previous = worker;
                address.send(0L);
                // Queued before the replacement was observed. Do not retry the
                // faulting mail, and never require the sender to rebind.
                address.send(2L);
                if (restart == 0) address.send(3L);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    var next = children.current("worker", Object.class).orElse(null);
                    if (next != null && next != previous) {
                        worker = next;
                        break;
                    }
                    Thread.sleep(2);
                }
                assertNotSame(previous, worker, "replacement " + restart);
                assertTrue(previous.awaitTermination(5, TimeUnit.SECONDS));
                worker.ready().get(5, TimeUnit.SECONDS);
                assertSame(address, children.instance("worker", Object.class).orElseThrow());
                long expected = restart == 0 ? 46L : 50L + 2L * restart;
                assertEquals(expected, worker.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                if (restart == 0) {
                    assertEquals(49L, worker.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                    address.send(1L);
                    assertEquals(50L, worker.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                }
            }
            assertEquals(16, children.restartEvents());
            assertEquals(0, children.abandonedMail());
            root.stop();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(baseline, language.actors().actorMemoryBytes());
        }
    }
}
