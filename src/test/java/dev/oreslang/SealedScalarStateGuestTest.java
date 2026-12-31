package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class SealedScalarStateGuestTest {
    @TempDir Path temp;
    private static final String ACTOR = """
            define actor Counter as
              state { let int count = 0; let bool ready = false; let String identity = ""; }
              on_start(): void using state.write {
                val String identity = process.unique_id();
                self.handle_state(critical-write |s| -> {
                  set s.ready <- true;
                  set s.identity <- identity;
                });
              }
              receive(ActorMail<int> mail): void using state.read, state.write {
                val count = self.handle_state(critical-write |s| -> {
                  set s.count <- s.count + 1;
                  return s.count;
                });
                val ready = self.handle_state(critical-read |s| -> s.ready);
                val identity = self.handle_state(critical-read |s| -> copy!! s.identity);
                if ready && identity.length > 0 do self.send(count); fi
                if count eq 2 do self.end(); fi
                return;
              }
            end
            """;

    @Test void actualSeparateIncarnationsAndScalarCopyOut() throws Exception {
        for (String head : new String[]{"define actor", "define isolated actor"}) {
            String source = ACTOR.replace("define actor", head) + """
                    pub async routine main(): void {
                      val first = spawn Counter();
                      val second = spawn Counter();
                      await first.get_ready();
                      await second.get_ready();
                      first.send(1);
                      second.send(1);
                      stdio.stdout.write((await first.outputs.next()).value.unwrap().value);
                      stdio.stdout.write((await second.outputs.next()).value.unwrap().value);
                      first.send(2);
                      second.send(2);
                      stdio.stdout.write((await first.outputs.next()).value.unwrap().value);
                      stdio.stdout.write((await second.outputs.next()).value.unwrap().value);
                      await first.get_done();
                      await second.get_done();
                      return;
                    }
                    """;
            Path file = temp.resolve("main.atto"); Files.writeString(file, source);
            var out = new ByteArrayOutputStream(); var err = new ByteArrayOutputStream();
            LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(), Set.of(), Map.of(), out, err);
            assertEquals("1122",out.toString(StandardCharsets.UTF_8),err.toString(StandardCharsets.UTF_8));
        }
    }

    @Test void guardAuthorizationAndEffectsRejectBeforeExecution() {
        String base = """
                define actor Counter as
                  state { let int count = 0; }
                  susp receive(ActorMail<int> mail): void AUTHORITY {
                    GUARD
                    return;
                  }
                end
                pub fnc main(): int { return 42; }
                """;
        String[][] controls = {
                {"using state.read", "self.handle_state(critical-write |s| -> { set s.count <- 1; });", "missing matching"},
                {"using state.read", "self.handle_state(critical-read |s| -> { set s.count <- 1; });", "read-only"},
                {"using state.write", "self.handle_state(critical-write |s| -> { rt cooperate; });", "unverified guarded statement"},
                {"using state.write", "val escaped = self.handle_state(critical-write |s| -> s);", "state view cannot escape"},
                {"using state.write", "self.handle_state(critical-write |s| -> { self.send(1); });", "unverified guarded statement"},
                {"using state.write", "self.handle_state(critical-write |s| -> { set s.count <- 1; }); val x = self.count;", "unknown"}
        };
        for (String[] control : controls) {
            String source = base.replace("AUTHORITY",control[0]).replace("GUARD",control[1]);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheck(source),source);
            assertTrue(failure.getMessage().toLowerCase(java.util.Locale.ROOT).contains(control[2]),failure::getMessage);
        }
    }
}
