package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.DeclarativeSupervisor;
import dev.oreslang.runtime.OresContext;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import java.util.concurrent.TimeUnit;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class NativeSupervisorTest {
    private static final String SOURCE = """
            define supervisor Root as
                policy{strategy: #one_for_one, max_restarts: 3, within_ms: 10000}
                async on_start() -> void {
                    await self.spawn_actor(Worker(42), restart: #permanent);
                }
            end
            pub routine main() -> void { return; }
            define actor Worker as
                state { let int value = 0; }
                init(int starting): void using state.write {
                    self.handle_state(critical-write |s| -> { set s.value <- starting; });
                }
                receive(ActorMail<int> mail): void using state.read {
                    val value = self.handle_state(critical-read |s| -> s.value);
                    self.send(Integer.div_trunc(value, mail.value));
                }
            end
            """;

    @Test void ordinaryCheckerPreservesForwardReferences() {
        var checked = TypeChecker.check(Parser.parse(SOURCE));
        var root = checked.modules().stream().flatMap(module -> module.declarations().stream())
                .filter(Ast.SupervisorDecl.class::isInstance).map(Ast.SupervisorDecl.class::cast)
                .findFirst().orElseThrow();
        assertEquals("Root", root.name());
        assertEquals(java.util.List.of(42L), root.children().getFirst().arguments());
    }

    @Test void invalidTreesAndSignaturesFailBeforeEvaluation() {
        for (String bad : java.util.List.of(
                SOURCE.replace("Worker(42)", "Worker()"),
                SOURCE.replace("Worker(42)", "Worker(1,2)"),
                SOURCE.replace("Worker(42)", "Worker(true)"),
                SOURCE.replace("Worker(42)", "Unknown(42)"),
                SOURCE.replace("Worker(42)", "Worker(9223372036854775808)"),
                SOURCE.replace("spawn_actor(Worker(42)", "spawn_supervisor(Root()"),
                SOURCE.replace("policy{", "policy(").replace("10000}", "10000)"),
                SOURCE.replace("ActorMail<int> mail", "int mail").replace("mail.value", "mail"),
                SOURCE.replace("int starting", "String starting"),
                SOURCE.replace("Root as", "Worker as"))) {
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(bad)), bad);
        }
    }

    private static DeclarativeSupervisor.Tree evaluate(Context context, String source) {
        context.eval(Source.newBuilder(OresLanguage.ID, source, "native.atto").buildLiteral());
        context.enter();
        try {
            var owner = (DeclarativeSupervisor.Owner) OresContext.get(null).linkedCodeUnit("native.atto");
            return owner.supervision().orElseThrow();
        } finally { context.leave(); }
    }

    @Test void normalEvaluationStartsAndReplaysConstructor() throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).build()) {
            var tree = evaluate(context, SOURCE);
            var children = tree.children();
            assertTrue(tree.root().ready().isDone());
            var original = children.current("Worker", Object.class).orElseThrow();
            assertTrue(original.ready().isDone());
            original.send(1L);
            assertEquals(42L, original.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            original.send(0L);
            assertTrue(original.awaitTermination(5, TimeUnit.SECONDS));
            long start = System.nanoTime();
            while (children.starts("Worker") < 2) {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(5)) fail("missing replacement");
                Thread.sleep(1);
            }
            var replacement = children.current("Worker", Object.class).orElseThrow();
            assertNotSame(original, replacement);
            replacement.ready().get(5, TimeUnit.SECONDS);
            replacement.send(1L);
            assertEquals(42L, replacement.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            tree.root().stop();
            assertTrue(tree.root().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static final String ORDERED = """
            define actor First as
                receive(ActorMail<int> mail) -> void { stdio.stdout.write(mail.value); }
                on_stop() -> void { stdio.stdout.write("A"); }
            end
            define supervisor Root as
                policy{strategy: #one_for_all, max_restarts: 2, within_ms: 10000}
                async on_start() -> void {
                    await self.spawn_supervisor(Group(), restart: #permanent);
                    await self.spawn_actor(Last(), restart: #permanent);
                }
            end
            define actor Last as
                receive(ActorMail<int> mail) -> void { return; }
                tear_down() -> void { stdio.stdout.write("B"); }
            end
            define supervisor Group as
                policy{strategy: #one_for_one, max_restarts: 2, within_ms: 10000}
                async on_start() -> void {
                    await self.spawn_actor(First(), restart: #permanent);
                }
            end
            pub routine main() -> void { return; }
            """;

    @Test void drainBeforeReverseShutdownAndJoinNestedChildren() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).out(out).build()) {
            var tree = evaluate(context, ORDERED);
            var group = tree.children().nested("Group").orElseThrow();
            var first = group.current("First", Object.class).orElseThrow();
            var last = tree.children().current("Last").orElseThrow();
            first.send(7L);
            tree.shutdown(java.time.Duration.ofSeconds(10));
            tree.shutdown(java.time.Duration.ofSeconds(1));
            assertTrue(first.awaitTermination(0, TimeUnit.SECONDS));
            assertTrue(last.awaitTermination(0, TimeUnit.SECONDS));
            assertThrows(RuntimeException.class, () -> first.send(1L));
            assertEquals(0, group.restartEvents());
            assertEquals(0, tree.children().restartEvents());
        }
        assertEquals("7BA", out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void missedDeadlineNeverReportsRetirement() throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).out(java.io.OutputStream.nullOutputStream()).build()) {
            var tree = evaluate(context, ORDERED);
            var first = tree.children().nested("Group").orElseThrow().current("First", Object.class).orElseThrow();
            assertThrows(IllegalArgumentException.class, () -> tree.shutdown(java.time.Duration.ZERO));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> tree.shutdown(java.time.Duration.ofNanos(1)));
            assertThrows(RuntimeException.class, () -> first.send(1L));
            tree.shutdown(java.time.Duration.ofSeconds(10));
        }
    }

    @Test void teardownAliasCannotBypassLifecycleAdmission() {
        for (var invalid : java.util.List.of("async on_stop()", "on_stop(int x)",
                "tear_down() -> void {} on_stop()")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(ORDERED.replace("on_stop()", invalid)));
        }
    }

    @Test void linkedExitRetiresTheSameTreeInReverseOrder() {
        var out = new java.io.ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).out(out).build()) {
            var unit = context.parse(Source.newBuilder(OresLanguage.ID, ORDERED, "linked.atto").buildLiteral());
            unit.execute(dev.oreslang.nodes.OresEvalRootNode.LINK_ONLY_COMMAND);
            unit.execute(dev.oreslang.nodes.OresEvalRootNode.INIT_ONLY_COMMAND);
            unit.execute(dev.oreslang.nodes.OresEvalRootNode.LINKED_EXIT_COMMAND);
        }
        assertEquals("BA", out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void initializerFailurePreventsMain() {
        var out = new java.io.ByteArrayOutputStream();
        String bad = SOURCE.replace("Worker(42)", "Worker(0)")
                .replace("set s.value <- starting;", "set s.value <- Integer.div_trunc(42, starting);")
                .replace("main() -> void { return;", "main() -> void { stdio.stdout.write(99); return;");
        TypeChecker.check(Parser.parse(bad));
        try (var context = Context.newBuilder(OresLanguage.ID).out(out).build()) {
            assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> evaluate(context, bad));
        }
        assertEquals(0, out.size());
    }
}
