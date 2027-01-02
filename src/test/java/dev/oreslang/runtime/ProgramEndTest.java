package dev.oreslang.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** What still cleans up when main fails or the process is told to stop (atto-spec, cleanup before an actor restarts). */
@Timeout(120)
final class ProgramEndTest {
    @TempDir Path temp;

    private static final String TWO_ACTORS = """
            define actor Old as
              susp receive(ActorMail<int> mail): void { try { await process.sleep_async(600000); } finally { stdio.println("old cleanup"); } }
              tear_down(): void { stdio.println("old down"); }
            end
            define actor Young as
              susp receive(ActorMail<int> mail): void { try { await process.sleep_async(600000); } finally { await process.sleep_async(10); stdio.println("young cleanup"); } }
              tear_down(): void { stdio.println("young down"); }
            end
            pub susp fnc main(): int {
              val a = await spawn Old();
              val b = await spawn Young();
              a.send(1); b.send(1);
              await process.sleep_async(300);
            """;

    /** What the program that failed last has written to stderr. */
    private List<String> errors;

    /** The program's lines. It has to fail with this message. */
    private List<String> fails(String program, String message) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        Path file = Files.writeString(temp.resolve("main.atto"), program);
        Throwable failure = assertThrows(RuntimeException.class, () -> LinkedProgramRunner.runWithInput(file,
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err));
        assertTrue(failure.toString().contains(message), failure.toString());
        errors = err.toString(StandardCharsets.UTF_8).lines().toList();
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    private int returns(String program, List<String> lines) throws Exception {
        var out = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, new ByteArrayOutputStream()).exitStatus();
        assertEquals(lines, out.toString(StandardCharsets.UTF_8).lines().toList());
        return status;
    }

    /** The program's lines. It gets SIGTERM once it has printed this line, and has to end with that status. */
    private List<String> stopped(String program, String at) throws Exception {
        Path file = Files.writeString(temp.resolve("main.atto"), program);
        Path log = temp.resolve("log");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Djava.library.path=" + System.getProperty("java.library.path", ""),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), "dev.atto.lang.launcher.AttoMain", file.toString()));
        Process process = new ProcessBuilder(command).redirectOutput(log.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            while (process.isAlive() && !Files.readString(log).lines().toList().contains(at)) Thread.sleep(20);
            process.destroy();
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), () -> "still running");
            assertEquals(143, process.exitValue());
            return Files.readString(log).lines().toList();
        } finally {
            process.destroyForcibly();
        }
    }

    private static void inOrder(List<String> lines, String... wanted) {
        int at = 0;
        for (String line : lines) if (at < wanted.length && line.equals(wanted[at])) at++;
        int found = at;
        assertEquals(wanted.length, at, () -> "no '" + wanted[found] + "' in its place: " + lines);
    }

    @Test
    void receivesCleanUpAndThenActorsTearDownWhenMainFails() throws Exception {
        List<String> lines = fails(TWO_ACTORS + "throw! new Error(\"asked\"); }", "asked");
        inOrder(lines, "old cleanup", "young down", "old down");
        inOrder(lines, "young cleanup", "young down");
        assertEquals(4, lines.size());
    }

    /** Messages that no receive has begun are not handled any more, and the program says how many. */
    @Test
    void waitingMessagesAreDroppedAndCounted() throws Exception {
        String program = """
                define serial actor Slow as
                  susp receive(ActorMail<int> mail): void { stdio.println("begin " + mail.value.to_string()); await process.sleep_async(600000); }
                end
                pub susp fnc main(): int {
                  val a = await spawn Slow();
                  for (let int i = 0; i < %d; set i <- i + 1) { a.send(i); }
                  await process.sleep_async(200);
                  throw! new Error("asked");
                }
                """;
        assertEquals(List.of("begin 0"), fails(program.formatted(4), "asked"));
        assertEquals(List.of("3 messages were not handled, because main failed"), errors);
        fails(program.formatted(2), "asked");
        assertEquals(List.of("1 message was not handled, because main failed"), errors);
        fails(program.formatted(1), "asked");
        assertEquals(List.of(), errors);
    }

    @Test
    void theSameHappensAfterAPanicOfMain() throws Exception {
        List<String> lines = fails(TWO_ACTORS + "panic! new Error(\"asked\"); }", "asked");
        inOrder(lines, "old cleanup", "young down", "old down");
        inOrder(lines, "young cleanup", "young down");
    }

    @Test
    void theSameHappensOnATerminateSignal() throws Exception {
        List<String> lines = stopped(TWO_ACTORS
                + "stdio.println(\"waits\"); await process.sleep_async(600000); return 1; }", "waits");
        inOrder(lines, "waits", "old cleanup", "young down", "old down");
        inOrder(lines, "waits", "young cleanup", "young down");
    }

    /**
     * The tasks run on while they are cancelled. If a scope's tasks were cancelled before the
     * task that waits for them, the scope would end normally and its owner would go on.
     */
    @Test
    void aTaskIsCancelledBeforeTheTasksThatItStarted() {
        int count = 50;
        List<Integer> cancelled = java.util.Collections.synchronizedList(new ArrayList<>());
        try (OresScheduler scheduler = new OresScheduler(1)) {
            OresFuture<Object> never = new OresFuture<>();
            for (int i = 0; i < count; i++) {
                int number = i;
                scheduler.start(resume -> OresScheduler.await(never)).whenCompleteRuntime((value, failure) -> cancelled.add(number));
            }
            scheduler.cancelProgramTasks();
            assertEquals(java.util.stream.IntStream.range(0, count).boxed().toList(), List.copyOf(cancelled));
        }
    }

    @Test
    void tearDownSeesWhatACleanupWrote() throws Exception {
        assertEquals(List.of("down 4"), fails("""
                define actor A as
                  state { let int count = 3; }
                  susp receive(ActorMail<int> mail): void {
                    try { await process.sleep_async(600000); }
                    finally { self.handle_state(critical-write |s| -> { s.count = s.count + 1; }); }
                  }
                  tear_down(): void { val n = self.handle_state(critical-read |s| -> s.count); stdio.println("down " + n.to_string()); }
                end
                pub susp fnc main(): int {
                  val a = await spawn A();
                  a.send(1);
                  await process.sleep_async(300);
                  throw! new Error("asked");
                }
                """, "asked"));
    }

    @Test
    void aCleanupThatNeverEndsIsDroppedAtTheLimit() throws Exception {
        long start = System.nanoTime();
        assertEquals(List.of("starts"), fails("""
                define actor A as
                  susp receive(ActorMail<int> mail): void {
                    try { await process.sleep_async(600000); }
                    finally { stdio.println("starts"); await process.sleep_async(600000); stdio.println("never"); }
                  }
                  tear_down(): void { stdio.println("never"); }
                end
                pub susp fnc main(): int {
                  val a = await spawn A();
                  a.send(1);
                  await process.sleep_async(300);
                  throw! new Error("asked");
                }
                """, "asked"));
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertTrue(seconds >= 5 && seconds < 40, "took " + seconds + " s");
    }

    @Test
    void aTaskThatNeverEndsItsCleanupIsDroppedAtTheLimit() throws Exception {
        assertEquals(List.of(), fails("""
                susp fnc work(): int {
                  susp defer { await process.sleep_async(600000); stdio.println("never"); };
                  await process.sleep_async(600000);
                  return 1;
                }
                pub susp fnc main(): int {
                  val w = task<int> { return await work(); };
                  await process.sleep_async(300);
                  if 1 == 1 do throw! new Error("asked"); fi
                  val n = await w;
                  return n;
                }
                """, "asked"));
    }

    @Test
    void aCleanupWaitsForATaskOfItsOwn() throws Exception {
        String work = """
                susp fnc work(): int {
                  susp defer {
                    val t = task<int> { await process.sleep_async(20); return 7; };
                    val n = trap! await t;
                    if n.is_ok() do stdio.println("inner cleaned"); else stdio.println("inner lost"); fi
                  };
                  await process.sleep_async(600000);
                  return 1;
                }
                pub susp fnc main(): int {
                  val w = task<int> { return await work(); };
                  await process.sleep_async(300);
                """;
        assertEquals(List.of("inner cleaned"), fails(work
                + "if 1 == 1 do throw! new Error(\"asked\"); fi val n = await w; return n; }", "asked"));
        assertEquals(List.of("waits", "inner cleaned"),
                stopped(work + "stdio.println(\"waits\"); val n = await w; return n; }", "waits"));
    }

    @Test
    void mainFinishesTheCleanupThatASignalFindsItIn() throws Exception {
        assertEquals(List.of("closes", "closed"), stopped("""
                pub susp fnc main(): int {
                  try { await process.sleep_async(1); }
                  finally {
                    stdio.println("closes");
                    await process.sleep_async(3000);
                    await process.sleep_async(1);
                    stdio.println("closed");
                  }
                  await process.sleep_async(1);
                  stdio.println("goes on");
                  return 1;
                }
                """, "closes"));
    }

    /** The task is told first, and its tasks are told before its own cleanup runs. */
    @Test
    void theTasksOfACancelledTaskCleanUpWhileItCleansUp() throws Exception {
        String slow = """
                susp fnc slow(string name): int {
                  susp defer { await process.sleep_async(10); stdio.println(name); };
                  await process.sleep_async(600000);
                  return 1;
                }
                """;
        String end = """
                pub susp fnc main(): int {
                  val w = task<int> { return await work(); };
                  await process.sleep_async(300);
                  w.cancel();
                  val n = trap! await w;
                  return 3;
                }
                """;
        assertEquals(3, returns(slow + """
                susp fnc work(): int {
                  susp defer {
                    val t = task<int> { await process.sleep_async(1000); return 7; };
                    val n = trap! await t;
                    if n.is_ok() do stdio.println("own"); else stdio.println("lost"); fi
                  };
                  val s = task<int> { return await slow("child"); };
                  return await s;
                }
                """ + end, List.of("child", "own")));
        assertEquals(3, returns(slow + """
                susp fnc work(): int {
                  task scope {
                    val s = task<int> { return await slow("child"); };
                    try { await process.sleep_async(600000); }
                    finally { await process.sleep_async(1000); stdio.println("own"); }
                  }
                  return 1;
                }
                """ + end, List.of("child", "own")));
    }

    /** A failed task stops the body of its scope: what the body started is told before the body cleans up. */
    @Test
    void theTasksOfAStoppedScopeBodyCleanUpWhileItCleansUp() throws Exception {
        assertEquals(3, returns("""
                pub susp fnc main(): int {
                  try {
                    task scope {
                      val c = task<int> { await process.sleep_async(50); throw! new Error("boom"); };
                      task scope {
                        val s = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("child"); } return 1; };
                        try { await process.sleep_async(600000); }
                        finally { await process.sleep_async(1000); stdio.println("own"); }
                      }
                    }
                  } catch (e) { stdio.println(e.message); }
                  return 3;
                }
                """, List.of("child", "own", "boom")));
    }

    /** The cleanup of a scope body that a failed task stopped goes on, and the signal is seen at the next wait. */
    @Test
    void aSignalDoesNotCutOffTheCleanupOfAStoppedScopeBody() throws Exception {
        assertEquals(List.of("closes", "closed", "caught", "told"), stopped("""
                pub susp fnc main(): int {
                  try {
                    task scope {
                      val c = task<int> { await process.sleep_async(5); throw! new Error("boom"); };
                      try { await process.sleep_async(600000); }
                      finally {
                        stdio.println("closes");
                        await process.sleep_async(3000);
                        await process.sleep_async(1);
                        stdio.println("closed");
                      }
                    }
                  } catch (e) { stdio.println("caught"); await process.sleep_async(600000); stdio.println("late"); }
                  finally { stdio.println("told"); }
                  return 1;
                }
                """, "closes"));
    }

    @Test
    void finallyRunsWhenTheTaskIsCancelledInCatch() throws Exception {
        assertEquals(3, returns("""
                susp fnc work(): int {
                  try { throw! new Error("boom"); }
                  catch (e) { await process.sleep_async(600000); stdio.println("late"); }
                  finally { await process.sleep_async(5); stdio.println("told"); }
                  return 1;
                }
                pub susp fnc main(): int {
                  val t = task<int> { return await work(); };
                  await process.sleep_async(200);
                  t.cancel();
                  val n = trap! await t;
                  return 3;
                }
                """, List.of("told")));
    }

    @Test
    void aWaitingDeferRunsInPlaceAndInReverseOrder() throws Exception {
        assertEquals(42, returns("""
                susp fnc work(int n): int {
                  let int left = n;
                  susp defer { await process.sleep_async(5); stdio.println("left " + left.to_string()); };
                  susp defer || -> { if left == 2 do return; fi await process.sleep_async(1); stdio.println("not printed"); };
                  set left <- left - 1;
                  stdio.println("body");
                  return 42;
                }
                pub susp fnc main(): int { val n = await work(3); return n; }
                """, List.of("body", "left 2")));
    }

    @Test
    void aFailingWaitingDeferDoesNotStopTheOthers() throws Exception {
        assertEquals(List.of("outer"), fails("""
                susp fnc work(): int {
                  susp defer { await process.sleep_async(5); stdio.println("outer"); };
                  susp defer { await process.sleep_async(5); throw! new Error("cleanup failed"); };
                  throw! new Error("body failed");
                }
                pub susp fnc main(): int { val n = await work(); return n; }
                """, "body failed"));
    }

    @Test
    void aWaitingDeferNeedsAFunctionThatMayWait() throws Exception {
        Throwable refused = assertThrows(Exception.class, () -> returns("""
                fnc plain(): int {
                  susp defer { await process.sleep_async(5); };
                  return 42;
                }
                pub susp fnc main(): int { return plain(); }
                """, List.of()));
        assertTrue(refused.toString().contains("E_SUSP_REQUIRED"), refused.toString());
    }

    /** A host that embeds a program may call it again in the same context. */
    @Test
    void aCallAfterAFailedOneRunsToItsEnd() throws Exception {
        var source = org.graalvm.polyglot.Source.newBuilder("ores", """
                pub susp fnc work(int n): int {
                  if n == 0 do throw! new Error("first"); fi
                  await process.sleep_async(20);
                  return n;
                }
                """, "again.atto").build();
        try (var context = org.graalvm.polyglot.Context.newBuilder("ores").allowAllAccess(false).build()) {
            var unit = context.parse(source);
            unit.execute(dev.oreslang.nodes.OresEvalRootNode.LINK_ONLY_COMMAND);
            unit.execute(dev.oreslang.nodes.OresEvalRootNode.INIT_ONLY_COMMAND);
            for (int round = 0; round < 2; round++) {
                var failure = assertThrows(RuntimeException.class,
                        () -> unit.execute(dev.oreslang.nodes.OresEvalRootNode.INVOKE_ROOT_PUBLIC_COMMAND, "work", 0));
                assertTrue(failure.getMessage().contains("first"), failure.getMessage());
                assertEquals(42, unit.execute(dev.oreslang.nodes.OresEvalRootNode.INVOKE_ROOT_PUBLIC_COMMAND, "work", 42).asInt());
            }
        }
    }
}
