package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Guest-language actor Task blocks must use actor-owned continuation scheduling. */
@Timeout(20)
final class SourceActorTaskBlockExecutionTest {
    @Test
    void trustedActorRunsCheckedTaskAndAwaitsItInsideItsMailboxTurn() throws Exception {
        assertEquals("42", run("""
                define serial actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    if mail.value == "run"; do
                      val int base = 40;
                      let Future<int> child = task {
                        rt cooperate;
                        return base + 2;
                      };
                      val int received = await child;
                      stdio.stdout.write(received);
                      return;
                    fi
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("run");
                  worker.send("stop");
                  await worker.get_done();
                  return;
                }
                """));
    }

    @Test
    void scalarTaskArgumentsSurviveTimerAndCooperationOnTwoActors(@TempDir Path app) throws Exception {
        Path main = app.resolve("main.atto");
        Files.writeString(app.resolve("helper.atto"), """
                fnc twice(int value): int { return value * 2; }
                pub async fnc delayed(int base, bool add): int {
                  await process.sleep_async(20);
                  rt cooperate;
                  val int doubled = twice(base);
                  await process.sleep_async(20);
                  if add then return doubled + 2; fi
                  return doubled;
                }
                """);
        Files.writeString(main, """
                import fnc delayed from "./helper.atto";
                define actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int result = await imports::delayed(mail.value, true);
                    self.send(result);
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val left = spawn Worker();
                  val right = spawn Worker();
                  await left.get_ready();
                  await right.get_ready();
                  left.send(20);
                  right.send(40);
                  val a = (await left.outputs.next()).value.unwrap();
                  val b = (await right.outputs.next()).value.unwrap();
                  stdio.stdout.write(a.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(b.value);
                  await left.get_done();
                  await right.get_done();
                  return;
                }
                """);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("42|82", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void trustedActorCountedGuestUsesAggregateAndPublishesResult() throws Exception {
        assertEquals("42|99", run("""
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val Channel<int> incoming = Channel.new<int>(3);
                    writech incoming, 10;
                    writech incoming, 11;
                    writech incoming, 99;
                    val Future<Array<int>> pending = select<int>(2) {
                      when readch incoming: int n -> { return n * 2; }
                    };
                    select over
                      when await pending: Array[int] values -> {
                        self.send(values[0] + values[1]);
                        self.send(readch incoming);
                      }
                    end
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("go");
                  val first = (await worker.outputs.next()).value.unwrap();
                  val remaining = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(remaining.value);
                  worker.stop();
                  await worker.get_done();
                  return;
                }
                """));
    }

    @Test
    void actorStateCannotEscapeThroughTaskCapture() {
        PolyglotException error = assertThrows(PolyglotException.class, () -> run("""
                define serial actor Worker as
                  state { let int count; }
                  on_start(): void { self.handle_state(critical-write |s| -> { s.count = 7; }); return; }
                  susp receive(ActorMail<String> mail): void {
                    let Future<int> child = task {
                      return self.handle_state(critical-read |s| -> s.count);
                    };
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("run");
                  await worker.get_done();
                  return;
                }
                """));
        assertTrue(error.getMessage().contains("uses handle_state inside a closure or task"), error::getMessage);
    }

    @Test
    void untrustedActorCannotBypassItsExistingTaskQuotaWithTrackedTask() {
        PolyglotException error = assertThrows(PolyglotException.class, () -> run("""
                define untrusted actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    let Future<int> child = task { return 1; };
                    self.end();
                    return;
                  }
                end
                pub routine main(): void { return; }
                """));
        assertTrue(error.getMessage().contains("quota-aware tracked task admission"),
                error::getMessage);
    }

    private static String run(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(
                        OresLanguage.ID, sourceText, "actor-task-block.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
