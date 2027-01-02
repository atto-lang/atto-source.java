package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** An actor's state and the messages it sends commit together, or neither does (atto-spec chapter 18). */
@Timeout(120)
final class ActorStepMailGuestTest {
    @TempDir Path temp;

    private int run(String program, ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
    }

    private void check(String program, int status, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int actual = run(program, out, err);
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(status, actual);
    }

    @Test void mailOfAFailedStepIsNotDelivered() throws Exception {
        check("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink = spawn Sink(); }
                  receive(ActorMail<int> mail): void using state.read {
                    val int n = mail.value;
                    val sink = self.handle_state(critical-read |s| -> s.sink);
                    sink.send(n * 10);
                    if n == 2 do throw! new Error("two"); fi
                    sink.send(n * 10 + 1);
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(1); r.send(2); r.send(3);
                  await process.sleep_async(500);
                  return 0;
                }
                """, 0, List.of("sink 10", "sink 11", "sink 30", "sink 31"), List.of("actor Relay restarted after a failure: two"));
    }

    @Test void anAwaitSendsWhatCameBeforeIt() throws Exception {
        check("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink = spawn Sink(); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val int n = mail.value;
                    val sink = self.handle_state(critical-read |s| -> s.sink);
                    sink.send(n);
                    await process.sleep_async(20);
                    sink.send(n + 1);
                    throw! new Error("after the await");
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(10);
                  await process.sleep_async(300);
                  r.send(20);
                  await process.sleep_async(500);
                  return 0;
                }
                """, 0, List.of("sink 10", "sink 20"), List.of("actor Relay restarted after a failure: after the await", "actor Relay restarted after a failure: after the await"));
    }

    @Test void mailSentBeforeAStopIsStillHandled() throws Exception {
        check("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Relay as
                  receive(ActorMail<int> mail): void {
                    val sink = spawn Sink();
                    sink.send(mail.value); sink.send(mail.value + 1);
                    stop! sink;
                    stdio.println("stopped");
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(1);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("stopped", "sink 1", "sink 2"), List.of());
    }

    @Test void mailOfACleanupIsDelivered() throws Exception {
        check("""
                define actor Sink as
                  state { let int total = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 1000 do stdio.println("total " + to_string(self.handle_state(critical-read |s| -> s.total))); return; fi
                    self.handle_state(critical-write |s| -> { s.total = s.total + n; });
                  }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink = spawn Sink(); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val int n = mail.value;
                    val sink = self.handle_state(critical-read |s| -> s.sink);
                    if n == 3 do sink.send(500); throw! new Error("asked"); fi
                    if n == 4 do sink.send(1000); return; fi
                    try { await process.sleep_async(600000); stdio.println("late"); }
                    finally { sink.send(n); }
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(1); r.send(2);
                  await process.sleep_async(300);
                  r.send(3); r.send(4);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("total 3"), List.of("actor Relay restarted after a failure: asked"));
    }

    @Test void mailOfAFailedCleanupIsDropped() throws Exception {
        check("""
                define actor Sink as
                  state { let int total = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 1000 do stdio.println("total " + to_string(self.handle_state(critical-read |s| -> s.total))); return; fi
                    self.handle_state(critical-write |s| -> { s.total = s.total + n; });
                  }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink = spawn Sink(); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val int n = mail.value;
                    val sink = self.handle_state(critical-read |s| -> s.sink);
                    if n == 3 do sink.send(500); throw! new Error("asked"); fi
                    if n == 4 do sink.send(1000); return; fi
                    try { await process.sleep_async(600000); stdio.println("late"); }
                    finally { sink.send(n); throw! new Error("refused"); }
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(1); r.send(2);
                  await process.sleep_async(300);
                  r.send(3); r.send(4);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("total 0"), List.of("actor Relay failed in a cleanup: refused", "actor Relay failed in a cleanup: refused", "actor Relay restarted after a failure: asked"));
    }

    @Test void mailKeepsItsOrderOverSteps() throws Exception {
        // Await the two actors in producer-to-consumer order before linked exit seals admission.
        check("""
                define actor Sink as
                  state { let int next = 0; let int wrong = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { if s.next != n do s.wrong = s.wrong + 1; fi s.next = n + 1; });
                    if n == 2999 do stdio.println("wrong " + to_string(self.handle_state(critical-read |s| -> s.wrong))); fi
                  }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink; }
                  init(ActorRef<Sink> target): void using state.write {
                    self.handle_state(critical-write |s| -> { s.sink = target; });
                  }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val int k = mail.value;
                    val sink = self.handle_state(critical-read |s| -> s.sink);
                    for (let int i = 0; i < 3; i++) { sink.send(k * 3 + i); }
                  }
                end
                pub susp fnc main(): int {
                  val sink = await spawn Sink();
                  val r = await spawn Relay(sink);
                  for (let int i = 0; i < 1000; i++) { r.send(i); }
                  stop! r;
                  await r.get_done();
                  stop! sink;
                  await sink.get_done();
                  return 0;
                }
                """, 0, List.of("wrong 0"), List.of());
    }
}
