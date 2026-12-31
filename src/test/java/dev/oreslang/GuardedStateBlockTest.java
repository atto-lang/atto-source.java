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

/** Actor state may hold an Array of scalars, used by ordinary statements inside a guard. */
final class GuardedStateBlockTest {
    @TempDir Path directory;

    private static final String HELPERS = """
            define pub module lists as
              pub fnc twice(int value) -> int { return value + value; }
              pub fnc put(borrow! mut Array<int> values, int value) -> int {
                values.add(twice(value));
                return values.size;
              }
              pub fnc copy(borrow! Array<int> values) -> Array<int> {
                val mut Array<int> result = new Array<int>();
                for (const value of values) { result.add(value); }
                return take! result;
              }
            end
            """;

    private static String program(String update, String snapshot) {
        return """
                import module lists from "./lists.atto";
                define class Put implements UnaryRequest<int> as
                  pub val int value;
                end
                define class All implements UnaryRequest<Array<int>> as
                  pub val int least;
                end
                define serial actor Log receives Put | All sends int | Array<int> as
                  state { let Array<int> values; let int total; }
                  init() using state.write {
                    val values = new Array<int>();
                    self.handle_state(critical-write |s| -> {
                      set s.values <- take! values;
                      set s.total <- 0;
                    });
                  }
                  receive(ActorMail<Put | All> mail): void using state.read, state.write {
                    do match<void> mail.value over
                      is Put as request -> {
                        val int value = request.value;
                        val int size = self.handle_state(critical-write |s| -> %s);
                        mail.respond_with(size).unwrap();
                      }
                      is All as request -> {
                        val int least = request.least;
                        val values = self.handle_state(critical-read |s| -> %s);
                        mail.respond_with(take! values).unwrap();
                      }
                    end;
                  }
                end
                define serial actor Doubler receives Put sends int as
                  receive(ActorMail<Put> mail): void {
                    mail.respond_with(mail.value.value * 2).unwrap();
                  }
                end
                pub susp fnc main() -> int {
                  val log = await spawn Log();
                  val first = await log.request(new Put(3));
                  val second = await log.request(new Put(4));
                  val all = (await log.request(new All(2))).unwrap();
                  val doubler = await spawn Doubler();
                  val doubled = await doubler.request(new Put(21));
                  log.stop();
                  await log.get_done();
                  doubler.stop();
                  await doubler.get_done();
                  if first.unwrap() != 1 || second.unwrap() != 2 do return 1; fi
                  if all.size != 2 || all.get(0) != 6 || all.get(1) != 8 do return 2; fi
                  return doubled.unwrap();
                }
                """.formatted(update, snapshot);
    }

    private static final String UPDATE = """
            {
              let int size = 0;
              if value < 0 do throw! new Error("negative"); fi
              set size <- lists.put(borrow! mut s.values, value);
              set s.total <- s.total + value;
              return size;
            }""";
    private static final String SNAPSHOT = """
            {
              if s.total < least || s.values.size < least do throw! new Error("short"); fi
              return lists.copy(borrow! s.values);
            }""";

    private int run(String source) throws Exception {
        Files.writeString(directory.resolve("lists.atto"), HELPERS);
        Path main = Files.writeString(directory.resolve("main.atto"), source);
        LinkedProgramRunner.validate(main, Map.of());
        return LinkedProgramRunner.runWithExitStatus(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test
    @Timeout(30)
    void statementsAndImportedFunctionsUseArrayAndScalarSlots() throws Exception {
        assertEquals(42, run(program(UPDATE, SNAPSHOT)));
    }

    private void refused(String update, String snapshot) {
        var failure = assertThrows(IllegalArgumentException.class, () -> run(program(update, snapshot)));
        String message = failure.getMessage() + failure.getCause();
        assertTrue(message.contains("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED")
                || message.contains("ownership error")
                || message.contains("E_IMMUTABLE_REBIND"), message);
    }

    @Test
    void aGuardCannotLeakStateWriteThroughAReadOrWait() {
        refused(UPDATE, "s.values");
        refused(UPDATE, "{ s.values.add(1); return lists.copy(borrow! s.values); }");
        refused(UPDATE, "{ set s.total <- 1; return lists.copy(borrow! s.values); }");
        refused("{ val alias = s; return s.values.size; }", SNAPSHOT);
        refused("{ stdio.stdout.write(\"x\"); return s.values.size; }", SNAPSHOT);
        refused("{ set value <- 1; return s.values.size; }", SNAPSHOT);
    }
}
