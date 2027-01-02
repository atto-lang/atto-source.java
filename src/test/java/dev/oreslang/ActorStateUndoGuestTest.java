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

/** A failed step is undone inside the arrays and maps of the state too, and the actor goes on (atto-spec chapter 18). */
@Timeout(120)
final class ActorStateUndoGuestTest {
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

    @Test void anArray() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.a.add(n); s.a.set(0, s.a.get(0) + 10); });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.a.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.a.get(0))));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1 11", "2 21"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aMap() throws Exception {
        check("""
                define actor Worker as
                  state { let Map<String,int> m = Map.of<String,int>("a" => 1, "b" => 2); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    val String key = "k" + to_string(n);
                    self.handle_state(critical-write |s| -> { s.m.set("a", n * 10); s.m.set(key, n); });
                    if n == 2 do
                      self.handle_state(critical-write |s| -> { s.m.delete("b"); });
                      throw! new Error("two");
                    fi
                    val String size = to_string(self.handle_state(critical-read |s| -> s.m.size));
                    val bool kept = self.handle_state(critical-read |s| -> s.m.get_optional("b") != None);
                    do match self.handle_state(critical-read |s| -> s.m.get_optional("a")) over
                      on Some(a) -> { stdio.println(size + " " + to_string(a) + " " + to_string(kept)); }
                      on None -> { stdio.println("no a"); }
                    end
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("3 10 true", "4 30 true"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void whatAnAwaitCommitted() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.a.add(n); });
                    await process.sleep_async(1);
                    self.handle_state(critical-write |s| -> { s.a.add(n); s.a.set(0, 7); });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.a.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.a.get(0))));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(2); await process.sleep_async(150); w.send(3); await process.sleep_async(150);
                  return 0;
                }
                """, 0, List.of("3 7"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void manyWritesInOneStep() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    for (let int i = 0; i < 2000; set i <- i + 1) {
                      self.handle_state(critical-write |s| -> { if s.a.size < 8 do s.a.add(0); else s.a.set(3, s.a.get(3) + 1); fi });
                    }
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.a.get(3)));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1992", "3992"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aChannelStillEndsIt() throws Exception {
        check("""
                define actor Worker as
                  state { let Channel<int> ch = Channel.new<int>(4); let int seen = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(n);
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1"), List.of("actor Worker ended after a failure: two"));
    }
}
