package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** A program can read why a request has no answer, and the text of any error that it caught. */
@Timeout(60)
final class RequestErrorGuestTest {
    private static final String ACTOR = """
            define class Square implements UnaryRequest<int> as pub val int n; end
            define actor Squarer receives Square sends int as
              susp receive(ActorMail<Square> mail): void {
                val int n = mail.value.n;
                if n == 2; do throw! new Error("two is bad"); fi
                if n == 3; do panic! new Error("three panics"); fi
                if n == 5; do await sleep(400); fi
                if n == 6; do await sleep(10); throw! new Error("six is late"); fi
                if n == 7; do val int most = 9223372036854775807; stdio.println((most + n).to_string()); fi
                if n != 4; do mail.respond_with(n * n).unwrap(); fi
              }
            end
            fnc show(Result<int, RequestError> got): void {
              stdio.println(match got over on Ok(v) -> v.to_string(), on Err(e) -> e.code.to_string() + " " + e.message end);
            }
            """;

    @TempDir
    Path temporary;

    @Test
    void theErrorSaysWhatTheActorThrew() throws Exception {
        assertEquals(List.of("1", "3 actor Squarer failed: two is bad", "3 actor Squarer failed: six is late",
                "3 actor Squarer failed: three panics"), run(ACTOR + """
                pub susp fnc main(): int {
                  val squarer = spawn Squarer();
                  show(await squarer.send(new Square(1)));
                  show(await squarer.send(new Square(2)));
                  show(await squarer.send(new Square(6)));
                  show(await squarer.send(new Square(3)));
                  stop! squarer;
                  return 42;
                }
                """));
    }

    /** The text of a failure that is not an error of the program stays with the host. */
    @Test
    void aFailureOfTheRuntimeGivesNoDetails() throws Exception {
        assertEquals(List.of("3 actor Squarer failed"), run(ACTOR + """
                pub susp fnc main(): int {
                  val squarer = spawn Squarer();
                  show(await squarer.send(new Square(7)));
                  stop! squarer;
                  return 42;
                }
                """));
    }

    @Test
    void everyOtherReasonHasItsNumber() throws Exception {
        assertEquals(List.of("3 The receive ended without an answer", "6 Request timed out",
                "1 Invalid request timeout_ms", "1 The actor has ended"), run(ACTOR + """
                pub susp fnc main(): int {
                  val squarer = spawn Squarer();
                  show(await squarer.send(new Square(4)));
                  show(await squarer.send(new Square(5), timeout_ms = 40));
                  show(await squarer.send(new Square(1), timeout_ms = 0 - 1));
                  stop! squarer;
                  await squarer.get_done();
                  show(await squarer.send(new Square(1)));
                  return 42;
                }
                """));
    }

    /** One message is being handled and one waits when the actor stops for good. */
    @Test
    void anActorThatEndsTellsWhoeverStillWaits() throws Exception {
        assertEquals(List.of("3 actor Slow failed: cannot go on", "5 actor Slow failed: cannot go on"), run("""
                define class Work implements UnaryRequest<int> as pub val int n; end
                define serial actor Slow receives Work sends int as
                  susp receive(ActorMail<Work> mail): void {
                    if mail.value.n < 4; do throw! new Error("once"); fi
                    await sleep(60);
                    throw! new Error("cannot go on");
                  }
                end
                fnc show(Result<int, RequestError> got): void {
                  stdio.println(match got over on Ok(v) -> v.to_string(), on Err(e) -> e.code.to_string() + " " + e.message end);
                }
                pub susp fnc main(): int {
                  val slow = spawn Slow();
                  for (let int i = 1; i < 4; set i <- i + 1) { val lost = await slow.send(new Work(i)); }
                  val first = task<Result<int, RequestError>> { return await slow.send(new Work(4)); };
                  await sleep(20);
                  val second = task<Result<int, RequestError>> { return await slow.send(new Work(5)); };
                  show(await first);
                  show(await second);
                  return 42;
                }
                """));
    }

    /** The parser adds the Error class only to files that name it. */
    @Test
    void aFileThatNamesNoErrorReadsTheTextOfOne() throws Exception {
        assertEquals(List.of("called Option::unwrap() on a None value!", "called Option"), run("""
                fnc value(Option<int> given): int { return given.unwrap(); }
                pub fnc main(): int {
                  try { stdio.println(value(None)); } catch (e) {
                    stdio.println(e.message + "!");
                    stdio.println(e.message.split_literal(":")[0]);
                  }
                  return 42;
                }
                """));
    }

    @Test
    void anUnknownMemberIsACompileError() {
        var refused = assertThrows(Exception.class, () -> run(ACTOR.replace("e.message", "e.reason") + """
                pub susp fnc main(): int { return 42; }
                """));
        assertTrue(refused.getMessage().contains("unknown RequestError member reason"), refused.getMessage());
    }

    private List<String> run(String source) throws Exception {
        Path program = Files.writeString(temporary.resolve("main.atto"), source);
        var out = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(program, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, errors).exitStatus();
        assertEquals(42, status, errors.toString());
        return out.toString().lines().toList();
    }
}
