package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ContinuationPayloadOwnershipTest {
    private static final String EXTRACT = "val envelope = take! receipt.pending;";
    private static final String SOURCE = """
            define class Receipt as
              pub val int code;
              pub val Option<Future<int>> pending;
            end
            susp fnc forward(rebind Future<int> f) -> Receipt {
              return new Receipt(0, Some(take! f));
            }
            pub susp fnc main() -> int {
              val Future<int> pending = task<int> { return 42; };
              val receipt = await forward(take! pending);
              val envelope = take! receipt.pending;
              val future = (take! envelope).unwrap();
              return await future;
            }
            """;

    @Test void exactLocalTransferCanDeliverOneRealTaskResult(@TempDir Path root) throws Exception {
        Path file = Files.writeString(root.resolve("main.atto"), SOURCE);
        LinkedProgramRunner.validate(file, Map.of());
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), err).exitStatus(), err.toString());
    }

    private static final String SELECTOR = """
            define class Status as
              pub val bool follower_finished;
              pub val int code;
            end
            define class Outcome as
              pub val int code;
              pub val Option<Future<int>> pending;
            end
            susp fnc run_scoped(bool block_work, Channel<bool> barrier,
                    rebind Future<int> follower_done) -> Outcome {
              val work = task<int> {
                if block_work do val signal = readch barrier; fi
                return 7;
              };
              val work_done = work.get_ready();
              val selected = await select<Status> fair over
                when await work_done: int code -> new Status(false, code),
                when await follower_done: int code -> new Status(true, code)
              end;
              if selected.follower_finished do
                work.cancel_task();
                return new Outcome(2, None);
              fi
              return new Outcome(selected.code, Some(take! follower_done));
            }
            """;

    @Test void losingFutureRightReturnsThroughSelectiveRecord(@TempDir Path root) throws Exception {
        String main = """
                pub susp fnc main() -> int {
                  val Channel<bool> barrier = Channel<bool>.bounded(1);
                  val follower = task<int> { val signal = readch barrier; return 35; };
                  val follower_done = follower.get_ready();
                  val result = await run_scoped(false, barrier, take! follower_done);
                  val code = result.code;
                  val pending = take! result.pending;
                  if pending.is_none() do return 1; fi
                  val future = (take! pending).unwrap();
                  writech barrier, true;
                  return code + await future;
                }
                """;
        Path file = Files.writeString(root.resolve("main.atto"), SELECTOR + main);
        LinkedProgramRunner.validate(file, Map.of());
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), err).exitStatus(), err.toString());
    }

    @Test void winningFollowerConsumesRightAndCancelsTheWork(@TempDir Path root) throws Exception {
        String main = """
                pub susp fnc main() -> int {
                  val Channel<bool> barrier = Channel<bool>.bounded(1);
                  val follower = task<int> { return 35; };
                  val follower_done = follower.get_ready();
                  val result = await run_scoped(true, barrier, take! follower_done);
                  val code = result.code;
                  val pending = take! result.pending;
                  if pending.is_some() do return 1; fi
                  return code + 40;
                }
                """;
        Path file = Files.writeString(root.resolve("main.atto"), SELECTOR + main);
        LinkedProgramRunner.validate(file, Map.of());
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), err).exitStatus(), err.toString());
        // The public Future<T> parameter can be either an ordinary Future or
        // a projected one-shot TaskFuture receipt. This erased provenance must
        // fail closed at observation even across a returned owned record.
        String invalid = SELECTOR.replace("return new Outcome(2, None);",
                "return new Outcome(2, Some(take! follower_done));")
                + main.replace("if pending.is_some() do return 1; fi\n  return code + 40;",
                "val receipt = (take! pending).unwrap();\n  return await receipt;");
        Files.writeString(file, invalid);
        var failure = assertThrows(RuntimeException.class, () -> LinkedProgramRunner.runWithExitStatus(
                file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream()));
        assertTrue(failure.toString().contains("E_TASK_RESULT_CONSUMED"), failure.toString());
    }

    private static void reject(String source, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void ordinaryCompilationInvalidatesTheOwnerIncludingOnExceptionalEdges() {
        for (String use : new String[]{
                EXTRACT + " val second = take! receipt.pending;",
                EXTRACT + " val stale = borrow! receipt.pending;",
                EXTRACT + " val whole = take! receipt;",
                "if receipt.code eq 0 do val other = take! receipt.pending; fi " + EXTRACT,
                "try { val other = take! receipt.pending; throw! new Error(\"stop\"); } "
                        + "catch (failure) { val other = take! receipt.pending; } " + EXTRACT,
                "loop { val other = take! receipt.pending; if receipt.code eq 0 do break; fi } " + EXTRACT
        }) reject(SOURCE.replace(EXTRACT, use), "E_MOVED");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                SOURCE.replace(EXTRACT, EXTRACT + " val int code = receipt.code;")));
        reject(SOURCE.replace("return new Receipt", "val first = new Receipt(2, Some(take! f)); return new Receipt"),
                "E_MOVED");
        reject(SOURCE.replace(EXTRACT, "val alias = borrow! receipt; " + EXTRACT + " val n = alias.code;"),
                "E_BORROW");
        // A second field that owns something stays in the receipt.
        String two = SOURCE.replace("int code;", "int code; pub val Option<Future<int>> extra;")
                .replace("Receipt(0, Some", "Receipt(0, None, Some");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(two));
        reject(two.replace(EXTRACT, EXTRACT + " val whole = take! receipt;"), "E_MOVED");
    }

    @Test void futuresCannotHideNonSendPayloadsOrGrantTaskTransfer() {
        for (String type : new String[]{"Result<Future<int>, Rc<int>>", "Future<Rc<int>>",
                "Result<Mutex<int>, Future<int>>", "Future<Option<Rc<int>>>", "Channel<Rc<int>>"}) {
            reject("susp fnc bad(rebind " + type + " value) -> int { return 0; } "
                    + "pub fnc main() -> int { return 42; }", "task-safe data");
        }
        // A susp call runs in its caller's task, and async fnc means susp fnc.
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                "susp fnc local(rebind Channel<Future<int>> value) -> int { return 0; } "
                        + "pub fnc main() -> int { return 42; }"));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                SOURCE.replace("susp fnc forward", "async fnc forward")));
    }
}
