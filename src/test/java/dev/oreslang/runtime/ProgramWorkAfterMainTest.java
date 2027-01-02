package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** When main returns, actors keep working until no work is left (atto-spec, S-68). */
@Timeout(60)
final class ProgramWorkAfterMainTest {
    @TempDir Path folder;

    private List<String> run(String source) throws Exception {
        Path program = Files.writeString(folder.resolve("main.atto"), source);
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals(0, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8).lines().sorted().toList();
    }

    /** Relay waits after main has returned. Last has nothing to do then, but it must still take mail. */
    @Test
    void anActorThatWaitedCanStillSendToAnIdleOne() throws Exception {
        assertEquals(List.of("1", "2", "3"), run("""
                define actor Last as
                  receive(ActorMail<int> mail): void { stdio.println(to_string(mail.value)); }
                end
                define actor Relay as
                  state { let ActorRef<Last> next; }
                  init(ActorRef<Last> n): void using state.write { self.handle_state(critical-write |s| -> { set s.next <- n; }); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val next = self.handle_state(critical-read |s| -> s.next);
                    if mail.value eq 2 { await sleep(40ms); }
                    next.send(mail.value);
                  }
                end
                pub susp fnc main(): int {
                  val last = await spawn Last();
                  val relay = await spawn Relay(last);
                  relay.send(1); relay.send(2); relay.send(3);
                  return 0;
                }
                """));
    }
}
