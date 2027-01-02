package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class DeclarativeSupervisorTest {
    private static final List<String> NAMES = List.of("Store", "Worker", "Sink");

    private static String fixture(String name) throws IOException {
        try (var stream = DeclarativeSupervisorTest.class.getResourceAsStream("/supervisor-recovery-v1/" + name)) {
            assertNotNull(stream, name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static OresContext load(Context context) throws IOException {
        context.eval(Source.newBuilder(OresLanguage.ID, fixture("actors.atto"), "actors.atto").buildLiteral());
        context.enter();
        try { return OresContext.get(null); }
        finally { context.leave(); }
    }

    private static Map<String, ActorRuntime.ActorCodeExecutor> bindings(OresContext language) {
        var executor = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("actors.atto");
        return Map.of("Store", executor, "Worker", executor, "Sink", executor);
    }

    static Stream<String> vectors() throws IOException {
        return fixture("traces.tsv").lines().skip(1);
    }

    private static void await(BooleanSupplier condition, String label) throws InterruptedException {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(5)) fail(label);
            Thread.sleep(1);
        }
    }

    private static ActorRuntime.ActorRef<Object> current(SupervisorStrategy.Children children, String name) {
        return children.current(name, Object.class).orElseThrow();
    }

    @ParameterizedTest
    @MethodSource("vectors")
    void replay(String row) throws Exception {
        String[] fields = row.split("\t");
        String[] times = fields[1].split(",");
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var runtime = language.actors();
            long baseline = runtime.actorMemoryBytes();
            var children = new SupervisorStrategy.Children();
            var now = new AtomicLong();
            var policy = IsolatePolicy.developer();
            var factory = DeclarativeSupervisor.link(fixture(fields[0] + ".atto"),
                    bindings(language), policy, children, now::get);
            var root = runtime.spawnShared(policy, factory);
            root.ready().get(5, TimeUnit.SECONDS);
            for (String name : NAMES) current(children, name).ready().get(5, TimeUnit.SECONDS);
            for (int i = 0; i < times.length; i++) {
                now.set(TimeUnit.MILLISECONDS.toNanos(Long.parseLong(times[i])));
                var before = NAMES.stream().map(n -> current(children, n)).toList();
                before.get(1).send(0L);
                String outcome = i == times.length - 1 ? fields[6] : "running";
                if (outcome.equals("escalated")) {
                    assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
                    assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class,
                            root.failure().orElseThrow());
                    break;
                }
                for (int j = 0; j < NAMES.size(); j++) {
                    String name = NAMES.get(j);
                    var old = before.get(j);
                    if (outcome.equals("worker_stopped") && name.equals("Worker")) {
                        await(() -> children.current(name).isEmpty(), "temporary child retired");
                        assertTrue(old.awaitTermination(5, TimeUnit.SECONDS));
                        continue;
                    }
                    if (Integer.parseInt(fields[2 + j]) > 1) {
                        await(() -> children.current(name).filter(ref -> ref != old).isPresent(), "replacement " + name);
                        assertTrue(old.awaitTermination(5, TimeUnit.SECONDS));
                        assertThrows(RuntimeException.class, () -> old.send(1L));
                    } else {
                        assertSame(old, current(children, name));
                    }
                    var live = current(children, name);
                    live.ready().get(5, TimeUnit.SECONDS);
                    live.send(1L);
                    assertEquals(42L, live.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                }
            }
            for (int i = 0; i < NAMES.size(); i++) {
                assertEquals(Long.parseLong(fields[i + 2]), children.starts(NAMES.get(i)), NAMES.get(i));
            }
            assertEquals(Long.parseLong(fields[5]), children.restartEvents());
            if (!fields[6].equals("escalated")) {
                assertTrue(root.failure().isEmpty());
                root.stop();
            }
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            await(() -> runtime.actorMemoryBytes() == baseline, "all actor memory released");
        }
    }

    @org.junit.jupiter.api.Test
    void rejectUnlinkedAndOutOfProfilePlans() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var available = bindings(language);
            String valid = fixture("single.atto");
            var children = new SupervisorStrategy.Children();
            for (String invalid : List.of(
                    valid.replace("Worker()", "Unbound()"),
                    valid.replace("#one_for_one", "#'one_for_one'"),
                    valid.replace("#transient", "#'transient'"),
                    valid.replace("max_restarts: 1", "max_restarts: 4097"),
                    valid.replace("10000", "9223372036855"),
                    valid.replace("10000", "9223372036854775808"),
                    valid.replace("self.spawn_actor", "self.spawn_supervisor"),
                    valid.replace("Worker()", "Worker(1)"),
                    valid.replace("on_start", "on_panic"),
                    valid.substring(0, valid.lastIndexOf("end")))) {
                assertThrows(IllegalArgumentException.class, () ->
                        DeclarativeSupervisor.link(invalid, available, IsolatePolicy.developer(), children), invalid);
            }
            for (String child : NAMES) assertEquals(0, children.starts(child));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"parens", "duplicate", "unknown", "zero-window", "foreign", "duplicate-child", "trailing"})
    void rejectBeforeRegistration(String name) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var available = bindings(language);
            long baseline = language.actors().actorMemoryBytes();
            var children = new SupervisorStrategy.Children();
            String source = fixture("reject-" + name + ".atto");
            assertThrows(IllegalArgumentException.class, () ->
                    DeclarativeSupervisor.link(source, available, IsolatePolicy.developer(), children));
            assertEquals(baseline, language.actors().actorMemoryBytes());
            for (String child : NAMES) assertTrue(children.current(child).isEmpty());
        }
    }
}
