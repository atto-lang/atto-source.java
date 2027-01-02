package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Recursion of plain functions, called from main and from an actor. The cases come from
 * the scalar frame drafts #23 and #24; the evaluator now meets them without a frame machine.
 */
final class GuestRecursionLanguageTest {
    private static final String CALLS = """
            pub fnc depth_sum(int n): int {
              if n == 0; do return 0; else return 1 + depth_sum(n - 1); fi
            }
            pub fnc tail_count(int n, int acc): int {
              if n == 0; do return acc; else return tail_count(n - 1, acc + 1); fi
            }
            pub fnc even(int n): int { if n == 0; do return 1; else return odd(n - 1); fi }
            pub fnc odd(int n): int { if n == 0; do return 0; else return even(n - 1); fi }
            pub fnc fib(int n): int {
              if n <= 1; do return n; else return fib(n - 1) + fib(n - 2); fi
            }
            pub fnc with_local(int n): int { val int twice = n + n; return twice; }
            """;

    @TempDir Path temp;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private String run(String source) throws Exception {
        Files.writeString(temp.resolve("calls.atto"), CALLS);
        Path main = temp.resolve("main.atto");
        Files.writeString(main, "import fnc {depth_sum, tail_count, even, fib, with_local} from \"./calls.atto\";\n" + source);
        out.reset();
        err.reset();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, err);
        return output();
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "imports::depth_sum(8) | 8", "imports::depth_sum(1024) | 1024", "imports::tail_count(100000, 0) | 100000",
            "imports::even(100000) | 1", "imports::fib(8) | 21", "imports::with_local(3) | 6"})
    void recursionGivesTheSameResultInMainAndInAnActor(String call, String expected) throws Exception {
        assertEquals(expected, run("pub suspends routine main(): void { val int n = " + call
                + "; stdio.stdout.write(n); return; }\n"));
        assertEquals(expected, run("""
                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    val int n = %s;
                    self.send(n);
                    self.end();
                    return;
                  }
                end
                pub suspends routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("go");
                  val next = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(next.value);
                  await worker.get_done();
                  return;
                }
                """.formatted(call)));
    }

    @Test
    void anActorThatExhaustsItsStackLeavesItsSiblingRunning() throws Exception {
        run("""
                define actor Exhausting as
                  receive(ActorMail<String> mail): void {
                    self.send("starting");
                    val int unreachable = imports::depth_sum(100000);
                    self.send("finished");
                    self.end();
                    return;
                  }
                end
                define actor Surviving as
                  receive(ActorMail<String> mail): void {
                    self.send("alive");
                    self.end();
                    return;
                  }
                end
                pub suspends routine main(): void {
                  val broken = spawn Exhausting();
                  val healthy = spawn Surviving();
                  await broken.get_ready();
                  await healthy.get_ready();
                  broken.send("start");
                  val first = (await broken.outputs.next()).value.unwrap();
                  healthy.send("run");
                  val second = (await healthy.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(second.value);
                  await healthy.get_done();
                  // The program must outlive the recursion, which is slow when the JIT is off.
                  // The actor restarts after it, so it ends only when it is told to.
                  stop! broken;
                  await broken.get_done();
                  stdio.stdout.write("|stopped");
                  return;
                }
                """);
        assertEquals("starting|alive|stopped", output());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains(
                "actor Exhausting restarted after a failure: StackOverflow"), err::toString);
    }
}
