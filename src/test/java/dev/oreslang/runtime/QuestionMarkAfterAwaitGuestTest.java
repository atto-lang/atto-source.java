package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code (await f())?} returns the error after the cleanups. */
@Timeout(60)
final class QuestionMarkAfterAwaitGuestTest {
    @TempDir Path temporary;

    @Test
    void returnsTheErrorThroughFinallyAndDefer() throws Exception {
        assertEquals(List.of("finally", "deferred", "4", "finally", "deferred", "true", "3", "5", "6", "true", "5", "9"), run("""
                susp fnc ask(int n): Result<int, Error> {
                  await sleep(1);
                  if n == 0 do return Err(new Error("zero")); fi
                  return Ok(n);
                }
                susp fnc both(int a, int b): Result<int, Error> {
                  defer stdio.println("deferred");
                  try {
                    val x = (await ask(a))?;
                    val y = 1 + (await ask(b))?;
                    return Ok(x + y);
                  } catch (Error e) {
                    stdio.println("caught");
                    return Ok(0);
                  } finally {
                    stdio.println("finally");
                  }
                }
                susp fnc loop_it(): Result<int, Error> {
                  let int sum = 0;
                  for (let int i = 3; i > -2; set i <- i - 1) {
                    set sum <- sum + (await ask(i))?;
                    stdio.println(sum);
                  }
                  return Ok(sum);
                }
                susp fnc some(bool yes): Option<int> {
                  await sleep(1);
                  return yes ? Some(4) : None;
                }
                susp fnc opt(bool yes): Option<int> { return Some(1 + (await some(yes))?); }
                pub susp fnc main(): int {
                  val one = await both(1, 2);
                  stdio.println(one.unwrap());
                  val two = await both(1, 0);
                  stdio.println(two.is_err());
                  val three = await loop_it();
                  stdio.println(three.is_err());
                  val four = await opt(true);
                  val five = await opt(false);
                  stdio.println(four.unwrap_or(0));
                  stdio.println(five.unwrap_or(9));
                  return 42;
                }
                """));
    }

    @Test
    void aSuspendingFunctionMayReturnARequestError() throws Exception {
        assertEquals(List.of("41"), run("""
                define class Add implements UnaryRequest<int> as pub val int n; end
                define serial actor Counter receives Add sends int as
                  receive(ActorMail<Add> mail): void {
                    do match mail.value over
                      on is Add as val add -> { mail.respond_with(add.n + 1).unwrap(); }
                    end
                  }
                end
                susp fnc ask(ActorRef<Counter> counter): Result<int, RequestError> {
                  val sum = (await counter.request(new Add(40)))?;
                  return Ok(sum);
                }
                pub susp fnc main(): int {
                  val counter = await spawn Counter();
                  val got = await ask(counter);
                  stdio.println(got.unwrap());
                  stop! counter;
                  return 42;
                }
                """));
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
