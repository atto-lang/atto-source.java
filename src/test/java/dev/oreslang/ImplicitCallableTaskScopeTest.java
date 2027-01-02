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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class ImplicitCallableTaskScopeTest {
    @TempDir Path directory;

    private void runGuest(String source, String expectedOutput) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, source);
        LinkedProgramRunner.validate(file, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err).exitStatus(), err.toString());
        assertEquals(expectedOutput, out.toString(StandardCharsets.UTF_8));
    }

    @Test void helperCannotReturnUntilUnfinishedChildRetires() throws Exception {
        runGuest("""
                susp fnc scoped(): int {
                  val Channel<int> entered = Channel<int>.bounded(1);
                  val work = task<int> {
                    defer stdio.stdout.write("child;");
                    writech entered, 1;
                    await process.sleep_async(10000);
                    return 1;
                  };
                  val ready = readch entered;
                  work.cancel_task();
                  return 42;
                }
                pub susp fnc main(): int {
                  val result = await scoped();
                  stdio.stdout.write("parent;");
                  return result;
                }
                """, "child;parent;");
    }

    @Test void ordinaryExitAutomaticallyCancelsDescendants() throws Exception {
        runGuest("""
                susp fnc scoped(): int {
                  val Channel<int> entered = Channel<int>.bounded(1);
                  val work = task<int> {
                    val nested = task<void> {
                      defer stdio.stdout.write("nested;");
                      writech entered, 1;
                      await process.sleep_async(10000);
                      return;
                    };
                    await process.sleep_async(10000);
                    return 1;
                  };
                  val ready = readch entered;
                  return 42;
                }
                pub susp fnc main(): int {
                  val result = await scoped();
                  stdio.stdout.write("parent;");
                  return result;
                }
                """, "nested;parent;");
    }

    @Test void parentCancellationUnwindsAnExplicitNestedScope() throws Exception {
        runGuest("""
                susp fnc scoped(): int {
                  val Channel<int> entered = Channel<int>.bounded(1);
                  val work = task<void> {
                    task scope {
                      val nested = task<void> {
                        defer stdio.stdout.write("nested;");
                        writech entered, 1;
                        await process.sleep_async(10000);
                        return;
                      };
                      await process.sleep_async(10000);
                    }
                    return;
                  };
                  val ready = readch entered;
                  work.cancel_task();
                  return 42;
                }
                pub susp fnc main(): int {
                  val result = await scoped();
                  stdio.stdout.write("parent;");
                  return result;
                }
                """, "nested;parent;");
    }

    @Test void syncCallableCannotDetachTaskAtReturn() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub fnc main(): int {
                  val work = task<int> { return 42; };
                  return 42;
                }
                """));
        assertTrue(failure.getMessage().contains("E_EFFECT"), failure::getMessage);
    }

    @Test void aLambdaMayHandItsTaskToTheCaller() throws Exception {
        runGuest("""
                pub susp fnc main(): int {
                  val start = |int x| -> { let Future<int> t = task { return x + 1; }; return t; };
                  let Future<int> first = start(20);
                  let Future<int> second = start(20);
                  val a = await first;
                  val b = await second;
                  stdio.stdout.write("done;");
                  return a + b;
                }
                """, "done;");
    }

    @Test void aFunctionThatReturnsAFutureHandsItsTasksToTheCaller() throws Exception {
        runGuest("""
                fnc plain(int x): Future<int> { const Future<int> t = task { rt cooperate; return x + 1; }; return t; }
                susp fnc waits(int x): Future<int> { val Future<int> t = task { rt cooperate; return x + 1; }; return t; }
                pub susp fnc main(): int {
                  val a = await plain(20);
                  val Future<int> pending = waits(20);
                  val b = await pending;
                  stdio.stdout.write("done;");
                  return a + b;
                }
                """, "done;");
    }

    @Test void aVoidLambdaCannotDropATask() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub fnc main(): int {
                  val start = |int x| -> void { val work = task<int> { return x; }; };
                  start(1);
                  return 42;
                }
                """));
        assertTrue(failure.getMessage().contains("E_EFFECT"), failure::getMessage);
    }

    @Test void aCaughtTaskFailureIsNotReportedAgain() throws Exception {
        runGuest("""
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  let Future<int> a = task { return bad("boom"); };
                  try { val int v = await a; } catch (e) { stdio.stdout.write("caught;"); }
                  stdio.stdout.write("end;");
                  return 42;
                }
                """, "caught;end;");
    }

    @Test void aFailedTaskLeavesItsSiblingsRunning() throws Exception {
        runGuest("""
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  let Future<int> a = task { return bad("boom"); };
                  let Future<int> b = task { return slow(); };
                  try { val int v = await a; } catch (e) { stdio.stdout.write("caught;"); }
                  return await b;
                }
                """, "caught;");
    }

    @Test void allSettledSeesEveryResultWhenOneTaskFails() throws Exception {
        runGuest("""
                import module future from "atto.std/future";
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  let Future<int> a = task { return bad("boom"); };
                  let Future<int> b = task { return slow(); };
                  stdio.stdout.write(await future.all_settled([a, b]));
                  return 42;
                }
                """, "[Err(Error{message=boom}), Ok(42)]");
    }

    @Test void anyWaitsForASuccessAfterAFailure() throws Exception {
        runGuest("""
                import module future from "atto.std/future";
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  let Future<int> a = task { return bad("boom"); };
                  let Future<int> b = task { return slow(); };
                  return await future.any([a, b]);
                }
                """, "");
    }

    @Test void aLoopMayCatchManyFailedTasks() throws Exception {
        runGuest("""
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  let int caught = 0;
                  for (let int i = 0; i < 100; set i <- i + 1) {
                    let Future<int> a = task { return bad("boom"); };
                    try { val int v = await a; } catch (e) { set caught <- caught + 1; }
                  }
                  stdio.stdout.write(caught);
                  return 42;
                }
                """, "100");
    }

    @Test void aFailureThatNobodyTookIsReportedByTheFunction() throws Exception {
        runGuest("""
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                susp fnc drops(): int {
                  let Future<int> a = task { return bad("first"); };
                  let Future<int> b = task { return bad("second"); };
                  try { val int v = await a; } catch (e) { stdio.stdout.write("first;"); }
                  await process.sleep_async(200);
                  return 1;
                }
                pub susp fnc main(): int {
                  try { val int v = await drops(); } catch (e) { stdio.stdout.write(e.message); }
                  return 42;
                }
                """, "first;second");
    }

    @Test void aWrittenTaskScopeStillStopsTheSiblings() throws Exception {
        runGuest("""
                susp fnc bad(String text): int { rt cooperate; throw! Error(text); }
                susp fnc slow(): int { await process.sleep_async(200); return 42; }
                pub susp fnc main(): int {
                  try {
                    task scope {
                      let Future<int> a = task { return bad("boom"); };
                      let Future<int> b = task { defer stdio.stdout.write("stopped;"); await process.sleep_async(10000); return 1; };
                      val int v = await b;
                    }
                  } catch (e) { stdio.stdout.write(e.message); }
                  return 42;
                }
                """, "stopped;boom");
    }

    private static final String SHARED = """
            susp fnc bad(): int { rt cooperate; throw! Error("boom"); }
            susp fnc hold(Future<int> f): void {
              let Future<int> c = share! f;
              let Future<int> d = share! f;
              %s
            }
            pub susp fnc main(): int {
              let Future<int> a = task { return bad(); };
              try { await hold(a); await process.sleep_async(100); } catch (e) { stdio.stdout.write("early;"); }
              stdio.stdout.write("end;");
              return 42;
            }
            """;

    @Test void sharingAResultIsNotTakingIt() {
        Exception failure = assertThrows(Exception.class, () -> runGuest(SHARED.formatted("rt cooperate;"), "end;"));
        assertTrue(failure.getMessage().contains("boom"), failure::getMessage);
    }

    @Test void catchingTheFailureOfASharedResultTakesIt() throws Exception {
        runGuest(SHARED.formatted("""
                try { val int v = await d; } catch (e) { stdio.stdout.write("caught;"); }"""), "caught;end;");
    }
}
