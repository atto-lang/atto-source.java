package dev.oreslang.runtime;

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

/** An actor that a program spawned restarts after a failure (atto-spec chapter 18). */
@Timeout(120)
final class ProgramActorRestartTest {
    @TempDir Path temp;

    /** Lines of different actors can come in any order, so both lists are compared sorted. */
    private void check(String program, int status, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int actual = LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
        assertEquals(output.stream().sorted().toList(), lines(out));
        assertEquals(reports.stream().sorted().toList(),
                lines(err).stream().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(status, actual);
    }

    private static List<String> lines(ByteArrayOutputStream bytes) {
        return bytes.toString(StandardCharsets.UTF_8).lines().sorted().toList();
    }

    @Test
    void theStepThatFailedIsUndoneAndQueuedMessagesAreHandled() throws Exception {
        check("""
                define actor Counter as
                  state { let int count = 0; let String last = "none"; let bool odd = false; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value; val String text = "saw " + to_string(n);
                    self.handle_state(critical-write |s| -> { s.count = s.count + n; s.last = text; s.odd = true; });
                    if n == 3 do throw! new Error("three"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.count)) + " " + self.handle_state(critical-read |s| -> s.last));
                  }
                end
                pub fnc main(): int {
                  val c = spawn Counter();
                  c.send(1); c.send(3); c.send(5);
                  return 7;
                }
                """, 7,
                List.of("1 saw 1", "6 saw 5"),
                List.of("actor Counter restarted after a failure: three"));
    }

    @Test
    void textFieldsKeepTheirCommittedValue() throws Exception {
        check("""
                define actor Log as
                  state { let String text = ""; }
                  receive(ActorMail<String> mail): void using state.read, state.write {
                    val String more = mail.value;
                    self.handle_state(critical-write |s| -> { s.text = s.text + more; });
                    if more eq "bad" do throw! new Error("refused"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.text));
                  }
                end
                pub fnc main(): int {
                  val log = spawn Log();
                  val other = spawn Log();
                  log.send("ab"); log.send("bad"); log.send("cdefghijklmnopqrstuvwxyz0123456789-é"); log.send("");
                  return 0;
                }
                """, 0,
                List.of("ab", "abcdefghijklmnopqrstuvwxyz0123456789-é", "abcdefghijklmnopqrstuvwxyz0123456789-é"),
                List.of("actor Log restarted after a failure: refused"));
    }

    @Test
    void anActorThatSpendsItsRestartsEndsAlone() throws Exception {
        check("""
                define actor Bad as
                  receive(ActorMail<int> mail): void { stdio.println("bad " + to_string(mail.value)); throw! new Error("no " + to_string(mail.value)); }
                end
                define actor Good as
                  receive(ActorMail<int> mail): void { stdio.println("good " + to_string(mail.value)); }
                end
                pub fnc main(): int {
                  val b = spawn Bad(); val g = spawn Good();
                  for (let int i = 0; i < 6; i++) { b.send(i); g.send(i); }
                  return 5;
                }
                """, 5,
                List.of("bad 0", "bad 1", "bad 2", "bad 3", "good 0", "good 1", "good 2", "good 3", "good 4", "good 5"),
                List.of("actor Bad restarted after a failure: no 0", "actor Bad restarted after a failure: no 1", "actor Bad restarted after a failure: no 2", "actor Bad ended after a failure: no 3"));
    }

    @Test
    void everyAwaitCommits() throws Exception {
        check("""
                define actor Steps as
                  state { let int n = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int k = mail.value;
                    self.handle_state(critical-write |s| -> { s.n = s.n + 10; });
                    await process.sleep_async(1);
                    self.handle_state(critical-write |s| -> { s.n = s.n + 100; });
                    if k == 1 do throw! new Error("after the await"); fi
                    await process.sleep_async(1);
                    stdio.println(self.handle_state(critical-read |s| -> s.n));
                  }
                end
                pub susp fnc main(): int {
                  val s = spawn Steps();
                  s.send(1);
                  await process.sleep_async(300);
                  s.send(2);
                  return 0;
                }
                """, 0,
                List.of("120"),
                List.of("actor Steps restarted after a failure: after the await"));
    }

    @Test
    void otherWaitingReceivesCleanUpAfterAThrowButNotAfterAPanic() throws Exception {
        check("""
                define actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int n = mail.value;
                    defer || -> { stdio.println("cleanup " + to_string(n)); };
                    if n == 0 do throw! new Error("thrown"); fi
                    if n == 100 do panic! new Error("panicked"); fi
                    await process.sleep_async(n);
                    stdio.println("done " + to_string(n));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(20001); w.send(0); w.send(1);
                  await process.sleep_async(300);
                  w.send(20002); w.send(100); w.send(2);
                  return 0;
                }
                """, 0,
                List.of("cleanup 0", "cleanup 20001", "done 1", "cleanup 1", "done 2", "cleanup 2"),
                List.of("actor Worker restarted after a failure: thrown", "actor Worker restarted after a failure: panicked"));
    }

    /** The receive that fails has other tasks: they end without cleanup after a panic, as the receive does. */
    @Test
    void otherTasksCleanUpAfterAThrowInATaskButNotAfterAPanic() throws Exception {
        check("""
                define actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int n = mail.value;
                    val other = task<int> {
                      try { await process.sleep_async(600000); } finally { stdio.println("cleanup " + to_string(n)); }
                      return 1;
                    };
                    val fails = task<int> {
                      await process.sleep_async(5);
                      if n == 1 do panic! new Error("panicked"); fi
                      throw! new Error("thrown");
                    };
                    val x = await fails;
                    stdio.println("survived");
                    val y = await other;
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); await process.sleep_async(300); w.send(2);
                  return 0;
                }
                """, 0, List.of("cleanup 2"),
                List.of("actor Worker restarted after a failure: panicked", "actor Worker restarted after a failure: thrown"));
    }

    @Test
    void onStartRunsForEveryIncarnation() throws Exception {
        check("""
                define actor Counter as
                  state { let int count = 0; let int starts = 0; }
                  on_start(): void using state.write { self.handle_state(critical-write |s| -> { s.starts = s.starts + 1; }); stdio.println("on_start"); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.count = s.count + n; });
                    if n == 3 do throw! new Error("three"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.count)) + " starts " + to_string(self.handle_state(critical-read |s| -> s.starts)));
                  }
                end
                pub fnc main(): int {
                  val c = spawn Counter();
                  c.send(1); c.send(3); c.send(5);
                  return 0;
                }
                """, 0,
                List.of("on_start", "1 starts 1", "on_start", "6 starts 2"),
                List.of("actor Counter restarted after a failure: three"));
    }

    @Test
    void aReferenceToAnotherActorSurvivesAndSoDoesThatActor() throws Exception {
        check("""
                define actor Sink as
                  state { let int total = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.total = s.total + n; });
                    stdio.println("sink " + to_string(self.handle_state(critical-read |s| -> s.total)));
                  }
                end
                define actor Relay as
                  state { let ActorRef<Sink> sink = spawn Sink(); }
                  receive(ActorMail<int> mail): void using state.read {
                    val int n = mail.value;
                    if n == 2 do throw! new Error("two"); fi
                    val sink = self.handle_state(critical-read |s| -> s.sink); sink.send(n);
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  r.send(1); r.send(2); r.send(4);
                  await process.sleep_async(500); // sends after main has returned: S-68
                  return 0;
                }
                """, 0,
                List.of("sink 1", "sink 5"),
                List.of("actor Relay restarted after a failure: two"));
    }

    @Test
    void anActorWithAnArrayInItsStateGoesOn() throws Exception {
        check("""
                define actor Keeper as
                  state { let Array<int> items = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value; self.handle_state(critical-write |s| -> { s.items.add(n); });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.items.size));
                  }
                end
                pub fnc main(): int {
                  val k = spawn Keeper();
                  k.send(1); k.send(2); k.send(3);
                  return 0;
                }
                """, 0,
                List.of("1", "2"),
                List.of("actor Keeper restarted after a failure: two"));
    }

    @Test
    void otherActorsAndQueuedMessagesAreNotAffected() throws Exception {
        check("""
                define actor Worker as
                  state { let int finished = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    val String text = "value " + to_string(n);
                    if n == 0 do throw! new Error("refused " + text); fi
                    await process.sleep_async(n);
                    self.handle_state(critical-write |s| -> { s.finished = s.finished + 1; });
                    val int finished = self.handle_state(critical-read |s| -> s.finished);
                    stdio.println(text);
                    if finished == 3 do stdio.println("done 3"); fi
                  }
                end
                define actor Other as
                  susp receive(ActorMail<int> mail): void {
                    val String text = "other " + to_string(mail.value);
                    await process.sleep_async(200);
                    stdio.println(text);
                  }
                end
                pub susp fnc main(): int {
                  val other = spawn Other();
                  other.send(1); other.send(2);
                  val worker = spawn Worker();
                  for (let int i = 1; i < 5; i++) { worker.send(20000 + i); }
                  worker.send(0);
                  for (let int i = 1; i < 4; i++) { worker.send(i); }
                  return 0;
                }
                """, 0,
                List.of("value 1", "value 2", "value 3", "done 3", "other 1", "other 2"),
                List.of("actor Worker restarted after a failure: refused value 0"));
    }

    @Test
    void anActorUnderWorkersRestartsToo() throws Exception {
        check("""
                define actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    if mail.value == 3 do stdio.println("next"); return; fi
                    try {
                      if mail.value == 2 do panic! new Error("asked"); fi
                      stdio.println("waits");
                      await process.sleep_async(600000);
                      stdio.println("late");
                    } finally { stdio.println("cleanup"); }
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker() under workers;
                  w.send(1); w.send(2); w.send(3);
                  stop! w;
                  await w.get_done();
                  return 42;
                }
                """, 42,
                List.of("waits", "next"),
                List.of("actor Worker restarted after a failure: asked"));
    }

    /** Three receives overlap: 1 and 2 wait, and 3 throws. */
    private static String worker(String waits, String after) {
        return """
                define actor Worker as
                  state { let int kept = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 3 do self.handle_state(critical-write |s| -> { s.kept = 500; }); throw! new Error("asked"); fi
                    if n == 4 do stdio.println("kept " + to_string(self.handle_state(critical-read |s| -> s.kept))); return; fi
                """ + waits + """
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2);
                  await process.sleep_async(300);
                  w.send(3);
                  w.send(4);
                """ + after + """
                  return 42;
                }
                """;
    }

    @Test
    void whatACleanupWritesIsThereAfterTheRestart() throws Exception {
        check(worker("""
                    try { await process.sleep_async(600000); stdio.println("late"); }
                    finally {
                      if n == 2 do await process.sleep_async(5); fi
                      self.handle_state(critical-write |s| -> { s.kept = s.kept + n; });
                    }
                """, ""), 42, List.of("kept 3"), List.of("actor Worker restarted after a failure: asked"));
    }

    @Test
    void aPanicInACleanupEndsTheOthersAndUndoesItsOwnStep() throws Exception {
        check(worker("""
                    try { self.handle_state(critical-write |s| -> { s.kept = 1; }); await process.sleep_async(600000); stdio.println("late"); }
                    finally {
                      stdio.println("cleanup");
                      self.handle_state(critical-write |s| -> { s.kept = 9; });
                      panic! new Error("worse");
                    }
                """, ""), 42, List.of("cleanup", "kept 1"),
                List.of("actor Worker failed in a cleanup: worse", "actor Worker restarted after a failure: asked"));
    }

    @Test
    void aCleanupThatAlreadyRunsGoesOnToItsEnd() throws Exception {
        check(worker("""
                    try { await process.sleep_async(1); }
                    finally {
                      await process.sleep_async(600);
                      self.handle_state(critical-write |s| -> { s.kept = s.kept + n; });
                      stdio.println("closed");
                    }
                    await process.sleep_async(1);
                    stdio.println("goes on");
                """, ""), 42, List.of("closed", "closed", "kept 3"), List.of("actor Worker restarted after a failure: asked"));
    }

    @Test
    void aDeferThatAlreadyRunsGoesOnToItsEnd() throws Exception {
        check(worker("""
                    defer await self.close(n);
                    await process.sleep_async(1);
                """, "").replace("  susp receive(", """
                  susp fnc close(int n): void using state.write {
                    await process.sleep_async(600);
                    self.handle_state(critical-write |s| -> { s.kept = s.kept + n; });
                    stdio.println("closed");
                    return;
                  }
                  susp receive("""), 42, List.of("closed", "closed", "kept 3"), List.of("actor Worker restarted after a failure: asked"));
    }

    @Test
    void aCleanupThatAlreadyRunsStopsAfterAPanic() throws Exception {
        check(worker("""
                    try { await process.sleep_async(1); }
                    finally { await process.sleep_async(600); stdio.println("closed"); }
                """, "").replace("throw! new Error(\"asked\")", "panic! new Error(\"asked\")"),
                42, List.of("kept 0"), List.of("actor Worker restarted after a failure: asked"));
    }

    @Test
    void aCancelledTaskEndsItsRunningCleanup() throws Exception {
        check("""
                pub susp fnc main(): int {
                  val Future<int> t = task {
                    try { await process.sleep_async(1); }
                    finally { stdio.println("closes"); await process.sleep_async(300); stdio.println("closed"); }
                    await process.sleep_async(1);
                    stdio.println("goes on");
                    return 1;
                  };
                  await process.sleep_async(100);
                  t.cancel();
                  val r = trap! await t;
                  if r.is_ok() do stdio.println("finished"); else stdio.println("cancelled"); fi
                  return 42;
                }
                """, 42, List.of("cancelled", "closed", "closes"), List.of());
    }

    @Test
    void aCleanupThatTakesTooLongIsDropped() throws Exception {
        check(worker("""
                    try { await process.sleep_async(600000); stdio.println("late"); }
                    finally {
                      if n == 2 do await process.sleep_async(600000); stdio.println("late"); fi
                      self.handle_state(critical-write |s| -> { s.kept = s.kept + n; });
                    }
                """, "await process.sleep_async(6000);"), 42, List.of("kept 1"), List.of("actor Worker restarted after a failure: asked"));
    }
}
