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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** `task scope` in actors, and the tasks that a function, method or receive leaves behind. */
@Timeout(60)
final class ActorTaskScopeGuestTest {
    @TempDir Path temp;

    private static final String LEAVES = """
              pub susp mtd leaves(): int {
                val child = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("child of the method"); } return 1; };
                await process.sleep_async(600000);
                return 1;
              }
            """;

    private String run(String source) throws Exception {
        Path main = temp.resolve("main.atto");
        Files.writeString(main, source);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        return out.toString(StandardCharsets.UTF_8);
    }

    /** What an actor of this kind prints when it receives one message and is then stopped. */
    private String receive(String kind, String body) throws Exception {
        return run("define " + kind + " actor Worker as\n" + LEAVES
                + "  susp receive(ActorMail<int> mail): void {\n" + body + "\n  }\n"
                + """
                  tear_down(): void { stdio.println("ended"); }
                end
                pub susp fnc main(): void {
                  val worker = await spawn Worker();
                  worker.send(1);
                  stop! worker;
                  await worker.get_done();
                }
                """);
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated", "shared"})
    void aScopeWaitsForItsChildren(String kind) throws Exception {
        assertEquals("child\nafter\nended\n", receive(kind, """
                task scope {
                  val child = task<int> { await process.sleep_async(30); stdio.println("child"); return 1; };
                }
                stdio.println("after");
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated", "shared"})
    void aFailedChildStopsItsSiblingsAndTheBody(String kind) throws Exception {
        assertEquals("sibling\nboom\nended\n", receive(kind, """
                try {
                  task scope {
                    val sibling = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("sibling"); } return 1; };
                    val bad = task<int> { await process.sleep_async(20); throw! new Error("boom"); };
                    await process.sleep_async(600000);
                    stdio.println("late");
                  }
                } catch (e) { stdio.println(e.message); }
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated", "shared"})
    void aStoppedBodyStopsTheMethodItWaitsForAndItsTasks(String kind) throws Exception {
        assertEquals("child of the method\nboom\nended\n", receive(kind, """
                try {
                  task scope {
                    val bad = task<int> { await process.sleep_async(50); throw! new Error("boom"); };
                    val n = await self.leaves();
                    stdio.println("late");
                  }
                } catch (e) { stdio.println(e.message); }
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated"})
    void anInnerScopeEndsBeforeTheOuterOne(String kind) throws Exception {
        assertEquals("inner\nboom\nended\n", receive(kind, """
                try {
                  task scope {
                    val bad = task<int> { await process.sleep_async(50); throw! new Error("boom"); };
                    task scope { val child = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("inner"); } return 1; }; }
                    stdio.println("late");
                  }
                } catch (e) { stdio.println(e.message); }
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated"})
    void aDeadlineStopsTheChildren(String kind) throws Exception {
        String printed = receive(kind, """
                try {
                  task scope deadline(50) { val child = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("child"); } return 1; }; }
                } catch (e) { stdio.println("expired"); }
                stdio.println("after");
                """);
        assertTrue(printed.startsWith("child\n"), printed);
        assertTrue(printed.endsWith("after\nended\n"), printed);
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated", "shared"})
    void aReceiveStopsTheTasksItLeavesBehind(String kind) throws Exception {
        assertEquals("returns\nleft behind\nended\n", receive(kind, """
                val left = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("left behind"); } return 1; };
                await process.sleep_async(20);
                stdio.println("returns");
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"serial", "isolated"})
    void manyScopesInOneReceive(String kind) throws Exception {
        assertEquals("200\nended\n", receive(kind, """
                let int rounds = 0;
                for (let int i = 0; i < 200; set i <- i + 1) {
                  try {
                    task scope { val bad = task<int> { await process.sleep_async(0); throw! new Error("boom"); }; await process.sleep_async(600000); }
                  } catch (e) { set rounds <- rounds + 1; }
                }
                stdio.println(to_string(rounds));
                """));
    }

    /** One receive waits in a scope while the other one fails, which restarts the actor. */
    @Test void aReceiveThatFailsCleansUpTheOpenScopeOfAnother() throws Exception {
        assertEquals("open\nchild\nover\n", run("define isolated actor Worker as\n" + LEAVES + """
                  susp receive(ActorMail<int> mail): void {
                    val n = mail.value;
                    if n == 2 do throw! new Error("crash"); fi
                    task scope {
                      val child = task<int> { try { await process.sleep_async(600000); } finally { stdio.println("child"); } return 1; };
                      await process.sleep_async(50);
                      stdio.println("open");
                    }
                    stdio.println("late");
                  }
                end
                pub susp fnc main(): void {
                  val worker = await spawn Worker();
                  worker.send(1);
                  await process.sleep_async(300);
                  worker.send(2);
                  stop! worker;
                  await worker.get_done();
                  stdio.println("over");
                }
                """));
    }

    /** A graceful stop waits for every receive, and only then runs tear_down. */
    @Test void tearDownFollowsTheLastOfSeveralWaitingReceives() throws Exception {
        assertEquals("20\n60\n100\nended\n", run("""
                define isolated actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val ms = mail.value;
                    await process.sleep_async(ms);
                    stdio.println(to_string(ms));
                  }
                  tear_down(): void { stdio.println("ended"); }
                end
                pub susp fnc main(): void {
                  val worker = await spawn Worker();
                  worker.send(100);
                  worker.send(20);
                  worker.send(60);
                  stop! worker;
                  await worker.get_done();
                }
                """));
    }

    @Test void outsideActorsAStoppedBodyAlsoStopsTheMethodItWaitsFor() throws Exception {
        assertEquals("child of the method\nboom\n", run("define class Box as\n  let int n;\n"
                + "  constructor(int n) { set self.n = n; }\n" + LEAVES + """
                end
                pub susp fnc main(): void {
                  val box = new Box(1);
                  try {
                    task scope {
                      val bad = task<int> { await process.sleep_async(50); throw! new Error("boom"); };
                      val n = await box.leaves();
                      stdio.println("late");
                    }
                  } catch (e) { stdio.println(e.message); }
                }
                """));
    }

    @Test void untrustedActorsStillHaveNoScope() {
        Throwable refused = assertThrows(Throwable.class, () -> run("""
                define untrusted actor Worker as
                  susp receive(ActorMail<int> mail): void { task scope { stdio.println("body"); } }
                end
                pub fnc main(): void { }
                """));
        StringBuilder all = new StringBuilder();
        for (Throwable t = refused; t != null; t = t.getCause()) all.append(t.getMessage()).append('\n');
        assertTrue(all.toString().contains("task scope is not enabled inside untrusted actors"), all.toString());
    }
}
