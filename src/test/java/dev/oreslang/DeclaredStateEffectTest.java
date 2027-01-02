package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** {@code using state.read, state.write} on the hooks of an actor with plain fields. */
@Timeout(60)
final class DeclaredStateEffectTest {
    private static String actor(String start, String receive) {
        return """
                define serial actor Counter as
                  let int count = 0;
                  on_start(): void %s {
                    self.handle_state(critical-write |s| -> { s.count = 4; });
                    return;
                  }
                  receive(ActorMail<int> mail): void %s {
                    self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                    self.send(self.handle_state(critical-read |s| -> s.count));
                    return;
                  }
                end
                """.formatted(start, receive);
    }

    @Test
    void aHookMayDeclareTheGuardsItUses() {
        for (String[] hooks : new String[][] {{"", ""}, {"using state.write", ""},
                {"using state.read, state.write", "using state.write, state.read"}}) {
            String source = actor(hooks[0], hooks[1]);
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source), source);
        }
    }

    @Test
    void aDeclarationThatMissesAGuardIsRefused() {
        for (String[] hooks : new String[][] {
                {"using state.read", "", "E_STATE_EFFECT: on_start uses critical-write and must declare 'using state.write'"},
                {"", "using state.write", "E_STATE_EFFECT: receive uses critical-read and must declare 'using state.read'"},
                {"using state.write, state.write", "", "invalid or duplicate state capability"}}) {
            String source = actor(hooks[0], hooks[1]);
            String message = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source), source).getMessage();
            assertTrue(message.contains(hooks[2]), message);
        }
    }
}
