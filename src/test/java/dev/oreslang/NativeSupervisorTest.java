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
}
