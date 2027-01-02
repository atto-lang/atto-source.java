package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Awaiting a cancelled task, and what the start and end hooks of an actor may do. */
@Timeout(60)
final class CancelledAwaitGuestTest {
    @TempDir Path temp;

    private static final String SLEEPER =
            "val child = task<int> { await process.sleep_async(600000); return 1; };\n";

    private String run(String source) throws Exception {
        Files.writeString(temp.resolve("lib.atto"), "pub fnc seven(): int { return 7; }\n");
        Files.writeString(temp.resolve("main.atto"), source);
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(temp.resolve("main.atto"), IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    private String main(String body) throws Exception {
        return run("susp fnc passes_on(): int {\n" + SLEEPER + "child.cancel_task(); return await child; }\n"
                + "pub susp fnc main(): void {\n" + body + "\n}\n");
    }

    @Test
    void trapGivesAnError() throws Exception {
        assertEquals("the task was cancelled\n", main(SLEEPER + """
                child.cancel_task();
                match trap! await child over
                  on Ok(value) -> { stdio.println("wrong"); }
                  on Err(failure) -> { stdio.println(failure.message); }
                end
                """));
    }

    @Test
    void catchTakesIt() throws Exception {
        assertEquals("the task was cancelled\nfinally\n", main(SLEEPER + """
                child.cancel_task();
                try { val x = await child.get_ready(); stdio.println("wrong"); }
                catch (e) { stdio.println(e.message); }
                finally { stdio.println("finally"); }
                """));
    }

    @Test
    void uncaughtItCancelsTheAwaitingFunctionAndTask() throws Exception {
        assertEquals("the task was cancelled\nthe task was cancelled\n", main("""
                try { val x = await passes_on(); stdio.println("wrong"); } catch (e) { stdio.println(e.message); }
                val outer = task<int> { return await passes_on(); };
                try { val x = await outer; stdio.println("wrong"); } catch (e) { stdio.println(e.message); }
                """));
    }

    /** A task that is cancelled itself runs its cleanup, and no handler of its own. */
    @Test
    void aTaskCannotCatchItsOwnCancellation() throws Exception {
        assertEquals("cleaned up\ncaller\n", main("""
                val child = task<int> {
                  try { await process.sleep_async(600000); stdio.println("wrong"); }
                  catch (e) { stdio.println("wrong catch"); }
                  finally { stdio.println("cleaned up"); }
                  stdio.println("went on");
                  return 1;
                };
                await process.sleep_async(20);
                child.cancel_task();
                try { val x = await child; } catch (e) { stdio.println("caller"); }
                """));
    }

    /** The same while the task awaits another one, which the cancellation reaches as well. */
    @Test
    void cancellingATaskThatAwaitsAnotherIsItsOwnCancellation() throws Exception {
        assertEquals("inner\nouter\ncaller\n", main("""
                val outer = task<int> {
                  val inner = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("inner"); } return 1; };
                  try { val x = await inner; stdio.println("wrong"); }
                  catch (e) { stdio.println("wrong catch"); }
                  finally { stdio.println("outer"); }
                  return 1;
                };
                await process.sleep_async(20);
                outer.cancel_task();
                try { val x = await outer; } catch (e) { stdio.println("caller"); }
                """).lines().sorted(java.util.Comparator.comparingInt(line -> "inner outer caller".indexOf(line)))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n")));
    }

    /** In a scope, the child that failed is the reason, and not the sibling that was cancelled for it. */
    @Test
    void aCancelledSiblingDoesNotReplaceTheFailureOfAScope() throws Exception {
        assertEquals("boom\n", main("""
                try {
                  task scope {
                    val sibling = task<int> { await process.sleep_async(600000); return 1; };
                    val bad = task<int> { await process.sleep_async(20); throw! new Error("boom"); };
                    try { val x = await bad; } catch (e) { }
                    val y = await sibling;
                    stdio.println("wrong");
                  }
                } catch (e) { stdio.println(e.message); }
                """));
    }

    /** A hook may call what it likes, also in a file with imports, as long as it does not wait. */
    @Test
    void hooksMayPrintAndLoopInAFileWithImports() throws Exception {
        for (String kind : new String[] {"shared", "serial", "isolated"}) {
            assertEquals("start 7\ngot\nend 4\n", run("import fnc seven from \"./lib.atto\";\ndefine " + kind + """
                     actor Worker as
                      on_start(): void { let int k = 0; while k < imports::seven() { set k <- k + 1; } stdio.println("start " + to_string(k)); }
                      susp receive(ActorMail<int> mail): void { await process.sleep_async(5); stdio.println("got"); }
                      tear_down(): void { let int k = 0; while k < 4 { set k <- k + 1; } stdio.println("end " + to_string(k)); }
                    end
                    pub susp fnc main(): void {
                      val worker = await spawn Worker();
                      worker.send(1);
                      stop! worker;
                      await worker.get_done();
                    }
                    """), kind);
        }
    }
}
