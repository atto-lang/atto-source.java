package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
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
}
