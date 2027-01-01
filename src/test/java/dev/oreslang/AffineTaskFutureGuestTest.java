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

final class AffineTaskFutureGuestTest {
    @TempDir Path directory;

    private void guest(String body) throws Exception { guest(body, null); }

    private void guest(String body, String expectedOutput) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, "pub susp fnc main(): int {\n" + body + "\n}\n");
        LinkedProgramRunner.validate(file, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err).exitStatus(), err.toString());
        if (expectedOutput != null) assertEquals(expectedOutput, out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void resultAndControlSplitAndInferredPrincipalType() throws Exception {
        guest("""
                val work = task<int> { return 42; };
                val receipt = work.get_ready();
                val result = await receipt;
                work.cancel_task();
                return result;
                """);
        guest("""
                val TaskFuture<int> work = task { return 42; };
                return await work.get_ready();
                """);
        guest("""
                val TaskFuture<int> work = task<int> { return 42; };
                val value = await work;
                work.cancel_task();
                return value;
                """);
    }

    @Test void observedWinnerLeavesLosingReceiptAvailable() throws Exception {
        guest("""
                val first = task<int> { return 20; };
                val second = task<int> { return 22; };
                val left = first.get_ready();
                val right = second.get_ready();
                val chosen = await select fair over
                  when await left: int number -> number,
                  when await right: int number -> number
                end;
                if chosen eq 20 then return chosen + await right; fi
                return chosen + await left;
                """);
    }

    @Test void cancellationAfterProjectionRetiresChildAndCleanupInScope() throws Exception {
        guest("""
                val Channel<int> entered = Channel<int>.bounded(1);
                task scope {
                  val worker = task<void> {
                    defer stdio.stdout.write("retired");
                    writech entered, 1;
                    await process.sleep_async(10000);
                    return;
                  };
                  val receipt = worker.get_ready();
                  val ready = readch entered;
                  worker.cancel_task();
                  worker.cancel_task();
                }
                return 42;
                """, "retired");
    }

    @Test void duplicateResultAndWrongControlFailAdmission() {
        for (String body : new String[]{
                "val t = task<int> { return 42; }; val f = t.get_ready(); val g = t.get_ready(); return await f;",
                "val t = task<int> { return 42; }; val a = await t; return a + await t;",
                "val t = task<int> { return 42; }; val f = t.get_ready(); val a = await f; return a + await f;",
                "val t = task<int> { return 42; }; val f = t.get_ready(); return await t;",
                "val t = task<int> { return 42; }; val f = t.get_ready(); f.cancel_task(); return 42;",
                "val t = task<int> { return 42; }; val f = t.get_ready(); await t.cancel_task(); return 42;"
        }) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck("pub susp fnc main(): int { " + body + " }"), body);
            assertTrue(failure.getMessage().contains("E_TASK_RESULT_CONSUMED")
                    || failure.getMessage().contains("E_TASK_CONTROL_TARGET")
                    || failure.getMessage().contains("E_AWAIT_TYPE"), failure::getMessage);
        }
    }
}
