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

/** An on_start or tear_down that waits: ready and the end of the actor come after it. */
@Timeout(120)
final class ActorWaitingHooksTest {
    @TempDir Path temp;

    private record Run(List<String> lines, int status, Throwable failure) { }

    private Run run(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        int status = -1;
        Throwable failure = null;
        try {
            status = LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                    IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                    ExecutionProfile.serverJit(), Set.of(), Map.of(),
                    new ByteArrayInputStream(new byte[0]), out, new ByteArrayOutputStream()).exitStatus();
        } catch (RuntimeException failed) {
            failure = failed;
        }
        return new Run(out.toString(StandardCharsets.UTF_8).lines().toList(), status, failure);
    }

    private void prints(String program, String... lines) throws Exception {
        Run run = run(program);
        if (run.failure != null) throw new AssertionError(run.lines.toString(), run.failure);
        assertEquals(List.of(lines), run.lines);
        assertEquals(7, run.status);
    }

    /** Nothing is sent to these actors and nobody waits for them. */
    @Test
    void aSpawnedActorStartsOnItsOwn() throws Exception {
        for (String hook : List.of("on_start(): void { stdio.println(\"started\"); }",
                "susp on_start(): void { await process.sleep_async(5); stdio.println(\"started\"); }"))
            prints("""
                    define actor Worker as
                      %s
                      receive(ActorMail<int> mail): void { }
                    end
                    pub susp fnc main(): int {
                      val w = spawn Worker();
                      await process.sleep_async(1500);
                      stdio.println("main ends");
                      return 7;
                    }
                    """.formatted(hook), "started", "main ends");
    }

    @Test
    void bothHooksCanHaveTasks() throws Exception {
        prints("""
                define actor Worker as
                  susp on_start(): void {
                    val a = task<int> { await process.sleep_async(5); return 3; };
                    val n = await a;
                    stdio.println("ready " + to_string(n));
                  }
                  receive(ActorMail<int> mail): void { stdio.println("mail"); }
                  susp tear_down(): void {
                    val a = task<int> { await process.sleep_async(5); return 4; };
                    val n = await a;
                    stdio.println("bye " + to_string(n));
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  stdio.println("spawned");
                  w.send(1);
                  await process.sleep_async(200);
                  stop! w;
                  await w.get_done();
                  stdio.println("done");
                  return 7;
                }
                """, "ready 3", "spawned", "mail", "bye 4", "done");
    }

    @Test
    void aHookThatWaitsIsASuspMethod() throws Exception {
        for (String hook : List.of("on_start", "tear_down")) {
            Run run = run("define actor Worker as\n  receive(ActorMail<int> mail): void { }\n  " + hook
                    + "(): void { await process.sleep_async(1); }\nend\n"
                    + "pub susp fnc main(): int { val w = await spawn Worker(); return 7; }\n");
            assertNotNull(run.failure, hook);
            assertTrue(run.failure.toString().contains("E_SUSP_REQUIRED"), run.failure.toString());
        }
    }

    @Test
    void mailWaitsForTheStart() throws Exception {
        prints("""
                define actor Worker as
                  state { let int base = 0; }
                  susp on_start(): void using state.read, state.write {
                    await process.sleep_async(100);
                    self.handle_state(critical-write |s| -> { s.base = 40; });
                  }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int base = self.handle_state(critical-read |s| -> s.base);
                    stdio.println(to_string(base + mail.value));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1);
                  w.send(2);
                  return 7;
                }
                """, "41", "42");
    }

    @Test
    void tearDownSeesTheStateAndAStopFromOutsideDoesNotWait() throws Exception {
        prints("""
                define actor Worker as
                  state { let int seen = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.seen = s.seen + n; });
                  }
                  susp tear_down(): void using state.read, state.write {
                    await process.sleep_async(600);
                    val int seen = self.handle_state(critical-read |s| -> s.seen);
                    stdio.println("saw " + to_string(seen));
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  w.send(20); w.send(22);
                  await process.sleep_async(200);
                  stop! w;
                  stdio.println("asked");
                  await w.get_done();
                  return 7;
                }
                """, "asked", "saw 42");
    }

    @Test
    void theProgramEndsAfterAWaitingTearDown() throws Exception {
        prints("""
                define actor Worker as
                  receive(ActorMail<int> mail): void { stdio.println("mail"); }
                  susp tear_down(): void { await process.sleep_async(50); stdio.println("down"); }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  w.send(1);
                  return 7;
                }
                """, "mail", "down");
    }

    @Test
    void theNewestTearsDownFirstWhenMainFails() throws Exception {
        Run run = run("""
                define actor Old as
                  susp receive(ActorMail<int> mail): void { try { await process.sleep_async(600000); } finally { stdio.println("old cleanup"); } }
                  susp tear_down(): void { stdio.println("old down"); await process.sleep_async(5); stdio.println("old gone"); }
                end
                define actor Young as
                  receive(ActorMail<int> mail): void { }
                  susp tear_down(): void {
                    val a = task<int> { await process.sleep_async(30); return 1; };
                    val n = await a;
                    stdio.println("young gone " + to_string(n));
                  }
                end
                pub susp fnc main(): int {
                  val a = await spawn Old();
                  val b = await spawn Young();
                  a.send(1);
                  await process.sleep_async(200);
                  if 1 == 1 do throw! new Error("main failed"); fi
                  return 7;
                }
                """);
        assertNotNull(run.failure, run.lines.toString());
        assertTrue(run.failure.toString().contains("main failed"), run.failure.toString());
        assertEquals(List.of("old cleanup", "young gone 1", "old down", "old gone"), run.lines);
    }

    @Test
    void aStartThatFailsAfterAWaitEndsTheActor() throws Exception {
        prints("""
                define actor Worker as
                  susp on_start(): void {
                    await process.sleep_async(5);
                    if 1 == 1 do throw! new Error("no luck"); fi
                  }
                  receive(ActorMail<int> mail): void { stdio.println("mail"); }
                  susp tear_down(): void { await process.sleep_async(1); stdio.println("down"); }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1);
                  val r = trap! await w.get_ready();
                  if r.is_ok() { stdio.println("ready"); } else { stdio.println("not ready"); }
                  return 7;
                }
                """, "not ready");
    }

    @Test
    void aRestartedActorWaitsInItsStartAgain() throws Exception {
        prints("""
                define actor Worker as
                  state { let int count = 0; }
                  susp on_start(): void { await process.sleep_async(5); stdio.println("start"); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    if mail.value == 0 do throw! new Error("asked"); fi
                    val int more = mail.value;
                    self.handle_state(critical-write |s| -> { s.count = s.count + more; });
                    val int n = self.handle_state(critical-read |s| -> s.count);
                    stdio.println(to_string(n));
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  w.send(1); w.send(0); w.send(2);
                  return 7;
                }
                """, "start", "1", "start", "3");
    }

    @Test
    void aTearDownThatFailsStillEndsTheActor() throws Exception {
        prints("""
                define actor Worker as
                  receive(ActorMail<int> mail): void { }
                  susp tear_down(): void {
                    await process.sleep_async(5);
                    stdio.println("down");
                    if 1 == 1 do throw! new Error("in tear_down"); fi
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  stop! w;
                  val r = trap! await w.get_done();
                  if r.is_ok() { stdio.println("fine"); } else { stdio.println("failed"); }
                  return 7;
                }
                """, "down", "failed");
    }

    /** A stop is graceful: the start ends, accepted mail is handled, then the actor tears down. */
    @Test
    void bothStopsLetAStartThatWaitsEnd() throws Exception {
        for (String stop : List.of("stop! w;", "w.stop();"))
            for (String wait : List.of("", "await process.sleep_async(100);"))
                prints("""
                        define actor Worker as
                          susp on_start(): void {
                            try { await process.sleep_async(300); stdio.println("started"); } finally { stdio.println("start cleanup"); }
                          }
                          receive(ActorMail<int> mail): void { stdio.println("mail"); }
                          susp tear_down(): void { await process.sleep_async(1); stdio.println("down"); }
                        end
                        pub susp fnc main(): int {
                          val w = spawn Worker();
                          w.send(1);
                          %s
                          %s
                          val ready = trap! await w.get_ready();
                          if ready.is_err() { stdio.println("never ready"); }
                          await w.get_done();
                          stdio.println("done");
                          return 7;
                        }
                        """.formatted(wait, stop), "started", "start cleanup", "mail", "down", "done");
    }

    @Test
    void bothStopsHandleTheMailThatWasAccepted() throws Exception {
        for (String stop : List.of("stop! w;", "w.stop();"))
            prints("""
                    define serial actor Worker receives int as
                      susp receive(ActorMail<int> mail): void { await process.sleep_async(20); stdio.println("mail"); return; }
                      tear_down(): void { stdio.println("down"); return; }
                    end
                    pub susp fnc main(): int {
                      val w = await spawn Worker();
                      w.send(1);
                      w.send(2);
                      w.send(3);
                      await process.sleep_async(30);
                      %s
                      await w.get_done();
                      stdio.println("done");
                      return 7;
                    }
                    """.formatted(stop), "mail", "mail", "mail", "down", "done");
    }

    /** Unlike a stop, cancel() ends an actor that never comes back from its receive, and main can catch that. */
    @Test
    void cancelEndsAnEndlessReceive() throws Exception {
        prints("""
                define serial actor Busy receives int as
                  receive(ActorMail<int> mail): void { let int i = 0; while true { set i <- i + 1; } return; }
                end
                pub susp fnc main(): int {
                  val w = await spawn Busy();
                  w.send(1);
                  await process.sleep_async(50);
                  w.cancel();
                  val last = trap! await w.get_done();
                  do match last over on Err(e) -> { stdio.println(e.message); } on _ -> { stdio.println("fine"); } end
                  return 7;
                }
                """, "actor Busy was cancelled");
    }

    @Test
    void anActorStoppedRightAfterItsSpawnStillStarts() throws Exception {
        prints("""
                define serial actor Worker receives int as
                  on_start(): void { stdio.println("started"); return; }
                  receive(ActorMail<int> mail): void { return; }
                  tear_down(): void { stdio.println("down"); return; }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  stop! w;
                  await w.get_done();
                  stdio.println("done");
                  return 7;
                }
                """, "started", "down", "done");
    }

    @Test
    void aParentAndItsChildBothWaitInTearDown() throws Exception {
        prints("""
                define actor Child as
                  receive(ActorMail<int> mail): void { }
                  susp tear_down(): void { await process.sleep_async(5); stdio.println("child down"); }
                end
                define actor Parent as
                  susp receive(ActorMail<int> mail): void { val c = await spawn Child(); stdio.println("child"); }
                  susp tear_down(): void { await process.sleep_async(5); stdio.println("parent down"); }
                end
                pub susp fnc main(): int {
                  val p = await spawn Parent();
                  p.send(1);
                  await process.sleep_async(300);
                  stop! p;
                  await p.get_done();
                  return 7;
                }
                """, "child", "parent down", "child down");
    }
}
