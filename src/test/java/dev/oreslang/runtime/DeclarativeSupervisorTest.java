package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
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
        return load(context, fixture("actors.atto"));
    }

    private static OresContext load(Context context, String actorSource) {
        context.eval(Source.newBuilder(OresLanguage.ID, actorSource, "actors.atto").buildLiteral());
        context.enter();
        try { return OresContext.get(null); }
        finally { context.leave(); }
    }

    private static Map<String, ActorRuntime.ActorCodeExecutor> bindings(OresContext language) {
        var executor = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("actors.atto");
        return Map.of("Store", executor, "Worker", executor, "Sink", executor);
    }

    @Test
    void sourcePolicyAndMixedStartupValuesSurviveRestart() throws Exception {
        String actors = """
            define serial actor Worker as
                state { let int n = 0; let String text = ""; let bool active = false; }
                init(int base, String label, bool enabled): void using state.write {
                    self.handle_state(critical-write |s| -> {
                        set s.n <- base;
                        set s.text <- label;
                        set s.active <- enabled;
                    });
                }
                receive(ActorMail<int> m): void using state.read {
                    val value = self.handle_state(critical-read |s| -> s.n);
                    val label = self.handle_state(critical-read |s| -> s.text);
                    val active = self.handle_state(critical-read |s| -> s.active);
                    if active do self.send(Integer.div_trunc(value + label.length, m.value)); fi
                }
            end
            """;
        String plan = """
            define supervisor Service as
                policy{
                    strategy: #one_for_one, max_restarts: 2, within_ms: 10000,
                    backoff: {initial_ms: 2, max_ms: 10, jitter_pct: 20},
                    shutdown: {order: #forward, drain: true, timeout_ms: 10000}
                }
                async on_start() -> void {
                    await self.spawn_actor(Worker(40, "xy", true), restart: #permanent);
                }
            end
            """;
        var unit = OresCompiler.compileSupervised(actors + plan);
        var program = unit.supervision();
        assertFalse(program.shutdownPolicy().reverse());
        assertTrue(program.shutdownPolicy().drain());
        for (String invalid : List.of(plan.replace("jitter_pct: 20", "jitter_pct: 101"),
                plan.replace("initial_ms: 2", "initial_ms: 12"),
                plan.replace("drain: true", "drain: true, drain: false"),
                plan.replace("timeout_ms: 10000", "timeout_ms: 0"),
                plan.replace("#forward", "#unknown"),
                plan.replace("40,", "false,")))
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileSupervised(actors + invalid));
        var defaults = SupervisorStrategy.Decision.DEFAULT;
        var retry = new SupervisorStrategy.Recovery(defaults, defaults, 2000, 10000, 20);
        for (int i = 0; i < 100; i++) {
            long delay = retry.delay(63);
            assertTrue(delay >= 8000 && delay <= 10000);
        }
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context, unit.actorSource());
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var root = language.actors().spawnShared(policy, program.link(bindings(language), policy,
                    children, Duration.ZERO, Duration.ZERO));
            root.ready().get(10, TimeUnit.SECONDS);
            var old = current(children, "Worker");
            var observer = old.watch();
            old.send(0L);
            await(() -> children.current("Worker").filter(ref -> ref != old).isPresent(), "replacement");
            assertTrue(old.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(2L, observer.reason());
            var fresh = current(children, "Worker");
            fresh.ready().get(10, TimeUnit.SECONDS);
            fresh.send(1L);
            assertEquals(42L, fresh.outputs().next().get(10, TimeUnit.SECONDS).value().value());
            new DeclarativeSupervisor.Tree(root, children, program.shutdownPolicy()).shutdown(Duration.ofSeconds(12));
            assertTrue(fresh.getDone().isDone());
        }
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
    @ValueSource(strings = {"group", "suffix"})
    void transientGroups(String mode) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var tree = fixture(mode + ".atto").replace("#permanent", "#transient");
            var root = language.actors().spawnShared(policy, DeclarativeSupervisor.link(
                    tree, bindings(language), policy, children, () -> 0L));
            root.ready().get(10, TimeUnit.SECONDS);
            var before = NAMES.stream().map(name -> current(children, name)).toList();
            before.get(1).send(0L);
            for (int i = 0; i < NAMES.size(); i++) {
                String name = NAMES.get(i);
                var old = before.get(i);
                boolean replace = i > 0 || mode.equals("group");
                if (replace) {
                    await(() -> children.current(name).filter(ref -> ref != old).isPresent(), "replacement " + name);
                    assertTrue(old.awaitTermination(5, TimeUnit.SECONDS));
                } else assertSame(old, current(children, name));
                var live = current(children, name);
                live.ready().get(5, TimeUnit.SECONDS);
                live.send(1L);
                assertEquals(42L, live.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                assertEquals(replace ? 2 : 1, children.starts(name));
            }
            assertEquals(1, children.restartEvents());
            current(children, "Worker").send(0L);
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class, root.failure().orElseThrow());
            assertEquals(1, children.restartEvents());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"group", "suffix"})
    @Timeout(90)
    void repeatedGroupRecovery(String mode) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var tree = fixture(mode + ".atto").replace("#permanent", "#transient")
                    .replace("max_restarts: 1", "max_restarts: 16");
            var root = language.actors().spawnShared(policy, DeclarativeSupervisor.link(
                    tree, bindings(language), policy, children, () -> 0L));
            root.ready().get(10, TimeUnit.SECONDS);
            var original = current(children, "Worker").watch();
            boolean group = mode.equals("group");
            for (int wave = 0; wave < 16; wave++) {
                var before = NAMES.stream().map(name -> current(children, name)).toList();
                before.get(group && wave >= 8 ? 2 : 1).send(0L);
                for (int i = 0; i < NAMES.size(); i++) {
                    String name = NAMES.get(i);
                    var old = before.get(i);
                    boolean replace = i > 0 || group;
                    if (replace) {
                        await(() -> children.current(name).filter(ref -> ref != old).isPresent(), "replacement " + name);
                        assertTrue(old.awaitTermination(5, TimeUnit.SECONDS));
                    } else assertSame(old, current(children, name));
                    var live = current(children, name);
                    live.ready().get(5, TimeUnit.SECONDS);
                    live.send(1L);
                    assertEquals(42L, live.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                    assertEquals(replace ? wave + 2 : 1, children.starts(name));
                }
                assertEquals(2L, original.reason());
                assertEquals(wave + 1, children.restartEvents());
            }
            current(children, "Worker").send(0L);
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class, root.failure().orElseThrow());
            assertEquals(16, children.restartEvents());
        }
    }

    @Test
    void permanentNormalExitConsumesBudget() throws Exception {
        var actors = fixture("actors.atto").replace(
                "self.send(Integer.div_trunc(42, m.value));",
                "if m.value == 1 do self.end(); fi self.send(Integer.div_trunc(42, m.value));");
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context, actors);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var tree = fixture("single.atto").replace("#transient", "#permanent")
                    .replace("max_restarts: 1", "max_restarts: 2");
            var root = language.actors().spawnShared(policy, DeclarativeSupervisor.link(
                    tree, bindings(language), policy, children, () -> 0L));
            root.ready().get(10, TimeUnit.SECONDS);
            var original = current(children, "Worker");
            var first = original.watch();
            original.send(1L);
            await(() -> children.current("Worker").filter(ref -> ref != original).isPresent(), "clean replacement");
            assertTrue(original.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, first.reason());
            original.getDone().get(5, TimeUnit.SECONDS);
            var next = current(children, "Worker");
            next.ready().get(5, TimeUnit.SECONDS);
            next.send(2L);
            assertEquals(21L, next.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            next.stop();
            await(() -> children.current("Worker").filter(ref -> ref != next).isPresent(), "stopped replacement");
            var last = current(children, "Worker");
            last.ready().get(5, TimeUnit.SECONDS);
            assertEquals(3, children.starts("Worker"));
            last.send(0L);
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class, root.failure().orElseThrow());
            assertEquals(2, children.restartEvents());
        }
    }

    @Test
    void siblingsShareRestartBudget() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var factory = DeclarativeSupervisor.link(fixture("single.atto").replace("#permanent", "#transient"),
                    bindings(language), policy, children, () -> 0L);
            var root = language.actors().spawnShared(policy, factory);
            root.ready().get(5, TimeUnit.SECONDS);
            var original = current(children, "Worker");
            var sibling = current(children, "Store");
            original.send(0L);
            await(() -> children.current("Worker").filter(ref -> ref != original).isPresent(), "worker restart");
            current(children, "Worker").ready().get(5, TimeUnit.SECONDS);
            assertSame(sibling, current(children, "Store"));
            sibling.send(0L);
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class, root.failure().orElseThrow());
            assertEquals(1, children.restartEvents());
            assertEquals(2, children.starts("Worker"));
            assertEquals(1, children.starts("Store"));
        }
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
    @ValueSource(strings = {"parens", "duplicate", "unknown", "zero-window", "foreign", "duplicate-child", "trailing", "cycle", "decision"})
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

    @Test
    void nestedPanicRestartsOnlyTheDirectChildAndChargesOnlyTheParent() throws Exception {
        var unit = OresCompiler.compileSupervised(fixture("actors.atto") + fixture("nested.atto"));
        var program = unit.supervision();
        assertEquals("Root", program.rootName());
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context, unit.actorSource());
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var root = language.actors().spawnShared(policy, program.link(bindings(language), policy,
                    children, Duration.ZERO, Duration.ZERO));
            root.ready().get(5, TimeUnit.SECONDS);
            var workers = current(children, "Workers");
            var sink = current(children, "Sink");
            var inner = children.nested("Workers").orElseThrow();
            var old = current(inner, "Worker");
            for (var ref : List.of(workers, sink, old)) assertTrue(ref.ready().isDone());
            old.send(0L);
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(ActorRuntime.ActorChildFailureException.class, workers.failure().orElseThrow());
            await(() -> children.starts("Workers") == 2, "new supervisor");
            current(children, "Workers").ready().get(5, TimeUnit.SECONDS);
            assertSame(sink, current(children, "Sink"));
            assertEquals(1, children.restartEvents());
            assertEquals(0, inner.restartEvents());
            var fresh = current(children.nested("Workers").orElseThrow(), "Worker");
            assertNotSame(old, fresh);
            assertThrows(RuntimeException.class, () -> old.send(1L));
            fresh.send(1L);
            assertEquals(42L, fresh.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            fresh.send(0L);
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class, root.failure().orElseThrow());
            assertEquals(1, children.restartEvents());
        }
    }

    @Test
    void stopOverridesPermanentWithoutChargingTheGroup() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var root = language.actors().spawnShared(policy, DeclarativeSupervisor.link(
                    fixture("stop.atto"), bindings(language), policy, children));
            root.ready().get(5, TimeUnit.SECONDS);
            var sink = current(children, "Sink");
            current(children, "Worker").send(0L);
            await(() -> children.current("Worker").isEmpty(), "stopped child");
            sink.send(1L);
            assertEquals(42L, sink.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            assertSame(sink, current(children, "Sink"));
            assertEquals(0, children.restartEvents());
            root.stop();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void delayedRestartWakesWithExponentialBackoff() throws Exception {
        var program = DeclarativeSupervisor.compile(fixture("single.atto").replace("max_restarts: 1", "max_restarts: 3"));
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var root = language.actors().spawnShared(policy, program.link(bindings(language), policy,
                    children, Duration.ofMillis(50), Duration.ofMillis(100)));
            root.ready().get(5, TimeUnit.SECONDS);
            for (int ordinal = 0; ordinal < 2; ordinal++) {
                long start = System.nanoTime();
                current(children, "Worker").send(0L);
                int expected = ordinal + 2;
                await(() -> children.starts("Worker") == expected, "timer fired");
                assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(50L << ordinal));
                current(children, "Worker").ready().get(5, TimeUnit.SECONDS);
            }
            root.stop();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void stopFencesPendingTimer() throws Exception {
        var program = DeclarativeSupervisor.compile(fixture("single.atto"));
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var language = load(context);
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            // Keep the retry pending for longer than the entire test timeout.
            var delay = Duration.ofMinutes(1);
            var root = language.actors().spawnShared(policy, program.link(bindings(language), policy,
                    children, delay, delay));
            root.ready().get(5, TimeUnit.SECONDS);
            current(children, "Worker").send(0L);
            await(() -> children.restartEvents() == 1, "retry admitted");
            root.stop();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, children.starts("Worker"));
            assertTrue(children.current("Worker").isEmpty());
        }
    }

    @Test
    void combinedSourceRequiresLocalDefinitionsAndRejectsInvalidTrees() throws Exception {
        String source = "// define supervisor Bogus as end\r\n" + fixture("actors.atto").replace("\n", "\r\n");
        String tree = fixture("nested.atto");
        var program = OresCompiler.compileSupervised(source + tree);
        assertEquals(source, program.actorSource());
        assertEquals(java.util.Set.of("Worker", "Sink"), program.supervision().requiredActors());
        for (String bad : List.of(
                tree.replace("Worker()", "Missing()"),
                tree.replace("spawn_supervisor(Workers()", "spawn_actor(Workers()"),
                tree.replace("spawn_supervisor(Workers()", "spawn_supervisor(Nonexistent()"),
                tree.replace("f.kind", "wrong.kind"),
                tree.replace("#failure", "#cancelled"),
                tree.replace("return #default;", "return #stop; return #escalate;"),
                tree + tree, tree + fixture("reject-cycle.atto").replace("Root", "Disconnected"))) {
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileSupervised(source + bad));
        }
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileSupervised(source));
    }

    private static volatile CountDownLatch entered;
    private static volatile CountDownLatch release;
    private static volatile boolean rejectInit;

    @ParameterizedTest
    @ValueSource(strings = {"initialFailure", "replacementFailure", "success"})
    void readyGatesLaterChildrenAndFailureUnwinds(String scenario) throws Exception {
        boolean fail = scenario.equals("initialFailure");
        rejectInit = false;
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
        var policy = IsolatePolicy.developer();
        var children = new SupervisorStrategy.Children();
        var mode = SupervisorStrategy.Restart.PERMANENT;
        var first = new SupervisorStrategy.ChildSpec<Object>("first", ActorRuntime.ActorKind.SHARED,
                policy, mode, ctx -> {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS) || rejectInit) throw new IllegalStateException("init rejected");
                    return (m, turn) -> {};
                });
        var later = new SupervisorStrategy.ChildSpec<Object>("later", ActorRuntime.ActorKind.SHARED,
                policy, mode, ctx -> (m, turn) -> { throw new IllegalStateException("recover group"); });
        var reject = new SupervisorStrategy.ChildSpec<Object>("reject", ActorRuntime.ActorKind.SHARED,
                policy, mode, ctx -> { throw new IllegalStateException("init failed"); });
        var defaults = SupervisorStrategy.Decision.DEFAULT;
        var factory = SupervisorStrategy.declarative(SupervisorStrategy.Mode.ONE_FOR_ALL, 1, Duration.ofSeconds(1),
                fail ? List.of(first, reject, later) : List.of(first, later), System::nanoTime, children,
                new SupervisorStrategy.Recovery(defaults, defaults, 0, 0));
        try (var runtime = new ActorRuntime()) {
            var root = runtime.spawnShared(policy, factory);
            var ready = root.ready();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(ready.isDone());
                assertEquals(0, children.starts("later"));
            } finally {
                release.countDown();
            }
            if (fail) {
                assertThrows(java.util.concurrent.ExecutionException.class, () -> ready.get(5, TimeUnit.SECONDS));
                assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
                assertEquals(0, children.starts("later"));
                assertEquals(0, children.restartEvents());
            } else {
                ready.get(5, TimeUnit.SECONDS);
                var old = current(children, "later");
                assertTrue(old.ready().isDone());
                entered = new CountDownLatch(1);
                release = new CountDownLatch(1);
                rejectInit = scenario.equals("replacementFailure");
                old.send(1L);
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    assertEquals(2, children.starts("first"));
                    assertEquals(1, children.starts("later"));
                    assertTrue(children.current("later").isEmpty());
                } finally {
                    release.countDown();
                }
                if (rejectInit) {
                    assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
                    assertTrue(root.failure().isPresent());
                    assertFalse(root.failure().get() instanceof SupervisorStrategy.RestartIntensityExceededException);
                    assertEquals(1, children.starts("later"));
                    assertEquals(1, children.restartEvents());
                    return;
                }
                await(() -> children.starts("later") == 2, "second registration after READY");
                current(children, "later").ready().get(5, TimeUnit.SECONDS);
                assertEquals(1, children.restartEvents());
                root.stop();
                assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}
