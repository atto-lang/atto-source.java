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

/** Whoever waits for the end of an actor that failed reads the actor's name and the program's own error. */
@Timeout(120)
final class ActorEndFailureTest {
    @TempDir Path temp;

    private List<String> lines(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    /** What two waits for the end of this actor print, after it got so many messages and was stopped if asked. */
    private List<String> end(String members, int messages, boolean stops) throws Exception {
        String wait = """
                  val outcome%1$d = trap! await w.get_done();
                  do match outcome%1$d over on Ok -> { stdio.println("fine"); } on Err(e) -> { stdio.println(e.message); } end
                """;
        return lines("define serial actor Worker as\n" + members + "end\npub susp fnc main(): int {\n"
                + "  val w = await spawn Worker();\n" + "  w.send(1);\n".repeat(messages)
                + (stops ? "  stop! w;\n" : "") + wait.formatted(1) + wait.formatted(2) + "  return 7;\n}\n");
    }

    private static List<String> twice(String line) { return List.of(line, line); }

    @Test
    void theErrorOfTheLastFailure() throws Exception {
        for (String verb : List.of("throw!", "raise!", "panic!")) {
            assertEquals(twice("actor Worker failed: no"),
                    end("  receive(ActorMail<int> mail): void { " + verb + " new Error(\"no\"); }\n", 4, false), verb);
        }
    }

    @Test
    void theErrorOfATaskThatNobodyAwaited() throws Exception {
        assertEquals(twice("actor Worker failed: in a task"), end("""
                  susp receive(ActorMail<int> mail): void {
                    val a = task<int> { await process.sleep_async(1); throw! new Error("in a task"); };
                    await process.sleep_async(50);
                  }
                """, 4, false));
    }

    @Test
    void theErrorOfTearDown() throws Exception {
        assertEquals(twice("actor Worker failed: in tear_down"), end("""
                  receive(ActorMail<int> mail): void { }
                  tear_down(): void { throw! new Error("in tear_down"); }
                """, 0, true));
    }

    @Test
    void theErrorOfOnStart() throws Exception {
        assertEquals(List.of("actor Worker failed to start: no start"), lines("""
                define actor Worker as
                  on_start(): void { throw! new Error("no start"); }
                  receive(ActorMail<int> mail): void { }
                end
                pub susp fnc main(): int {
                  val w = trap! await spawn Worker();
                  do match w over on Ok(worker) -> { stdio.println("fine"); } on Err(e) -> { stdio.println(e.message); } end
                  return 7;
                }
                """));
    }

    @Test
    void theTextOfAHostExceptionStaysWithTheHost() throws Exception {
        assertEquals(twice("actor Worker failed"), end("""
                  receive(ActorMail<int> mail): void {
                    val numbers = [1, 2];
                    stdio.println(to_string(numbers[mail.value + 5]));
                  }
                """, 4, false));
    }

    @Test
    void aRestartedActorCanStillEndWell() throws Exception {
        assertEquals(twice("fine"), end("""
                  receive(ActorMail<int> mail): void { throw! new Error("no"); }
                """, 2, true));
    }
}
