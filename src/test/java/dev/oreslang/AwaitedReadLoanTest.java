package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** A directly awaited function may keep a read-only loan while it is suspended. */
final class AwaitedReadLoanTest {
    @TempDir Path directory;

    private int run(String source) throws Exception {
        Path main = Files.writeString(directory.resolve("main.atto"), source);
        LinkedProgramRunner.validate(main, Map.of());
        return LinkedProgramRunner.runWithExitStatus(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    private static String program(String signature, String body, String main) {
        return """
                susp fnc last(Channel<int> channel, %s) -> int {
                  let int total = 0;
                  let int at = 0;
                  while at < values.size do
                    writech channel, values.get(at);
                    set total <- total + readch channel;
                    %s
                    set at <- at + 1;
                  done
                  return total;
                }
                susp fnc outer(Channel<int> channel, borrow! Array<int> values) -> int {
                  return await last(channel, borrow! values);
                }
                pub susp fnc main() -> int {
                  val Channel<int> channel = Channel<int>.bounded(2);
                  val mut Array<int> values = new Array<int>();
                  values.add(40); values.add(2);
                  %s
                }
                """.formatted(signature, body, main);
    }

    @Test
    @Timeout(30)
    void theOwnerIsReadAcrossSuspensionsAndUsableAfterwards() throws Exception {
        assertEquals(42, run(program("borrow! Array<int> values", "", """
                val int first = await outer(channel, borrow! values);
                values.add(1);
                if channel.depth != 0 do return 1; fi
                if await last(channel, borrow! values) == 0 do return 3; fi
                return first;
                """)));
    }

    @Test
    @Timeout(30)
    void depthCountsOnlyBufferedValues() throws Exception {
        assertEquals(7, run("""
                pub susp fnc main() -> int {
                  val Channel<int> channel = Channel<int>.bounded(2);
                  if channel.depth != 0 do return 1; fi
                  writech channel, 3;
                  writech channel, 4;
                  if channel.depth != 2 do return 2; fi
                  val int first = readch channel;
                  if channel.depth != 1 do return 3; fi
                  channel.close();
                  if channel.depth != 1 do return 4; fi
                  val int second = readch channel;
                  if channel.depth != 0 do return 5; fi
                  return first + second;
                }
                """));
    }

    @Test
    @Timeout(30)
    void anActorMayLendFieldsOfItsOwnMessage() throws Exception {
        Files.writeString(directory.resolve("sums.atto"), """
                define pub module sums as
                  pub fnc total(borrow! Array<int> values) -> int {
                    let int result = 0;
                    for (const value of values) { set result <- result + value; }
                    return result;
                  }
                end
                """);
        assertEquals(42, run("""
                import module sums from "./sums.atto";
                define class Sum implements UnaryRequest<int> as
                  pub val Array<int> values;
                end
                define serial actor Adder receives Sum sends int as
                  receive(ActorMail<Sum> mail): void {
                    mail.respond_with(sums.total(borrow! mail.value.values)).unwrap();
                  }
                end
                pub susp fnc main() -> int {
                  val mut Array<int> values = new Array<int>();
                  values.add(40); values.add(2);
                  val adder = await spawn Adder();
                  val answer = await adder.request(new Sum(take! values));
                  adder.stop();
                  await adder.get_done();
                  return answer.unwrap();
                }
                """));
    }

    private void refused(String source) {
        var failure = assertThrows(IllegalArgumentException.class, () -> run(source));
        String message = failure.getMessage() + failure.getCause();
        assertTrue(message.contains("E_LOAN_SUSPEND") || message.contains("E_TASK_CAPTURE") || message.contains("async task boundary")
                || message.contains("E_BORROW") || message.contains("E_LIFETIME"), message);
    }

    @Test
    void mutableAndUnawaitedAndTaskLoansStayRefused() {
        String direct = "return await last(channel, borrow! values);";
        refused(program("borrow! mut Array<int> values", "", "return await last(channel, borrow! mut values);"));
        refused(program("borrow! Array<int> values", "",
                "val pending = last(channel, borrow! values); values.add(1); return await pending;"));
        refused(program("borrow! Array<int> values",
                "val job = task<int> { return values.get(0); }; set total <- total + await job;", direct));
    }
}
