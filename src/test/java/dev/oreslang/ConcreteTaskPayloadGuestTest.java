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

final class ConcreteTaskPayloadGuestTest {
    @TempDir Path directory;

    private static final String TYPES = """
            define class User as
              pub val String name;
              pub val int id;
            end
            define class Entry as
              pub val int sequence;
            end
            """;
    private static final String BODY = """
            pub susp fnc main(): int {
              val user_task = task<Result<Option<User>,String>> {
                await process.sleep_async(1);
                return Ok(Some(new User("café", 20)));
              };
              val logs_task = task<Result<Array<Entry>,String>> {
                val Array<Entry> entries = new Array<Entry>();
                entries.add(new Entry(22));
                await process.sleep_async(1);
                return Ok(take! entries);
              };
              val user_result = await user_task;
              val user_opt = (take! user_result).unwrap();
              val user = (take! user_opt).unwrap();
              val logs_result = await logs_task;
              val logs = (take! logs_result).unwrap();
              if user.name neq "café" || logs.size neq 1 then return 1; fi
              return user.id + logs[0].sequence;
            }
            """;

    private void runGuest(String source) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, source);
        LinkedProgramRunner.validate(file, Map.of());
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), stdout, stderr).exitStatus(), stderr.toString());
    }

    @Test void independentTasksReturnOwnedNestedValues() throws Exception {
        runGuest(TYPES + BODY);
    }

    @Test void emptyPlacementPreservesIndependentOwnedNestedResults() throws Exception {
        runGuest(TYPES + BODY.replace("task<Result<Option<User>,String>> {",
                        "task<Result<Option<User>,String>> with {} {")
                .replace("task<Result<Array<Entry>,String>> {",
                        "task<Result<Array<Entry>,String>> with {} {"));
    }

    @Test void importedNominalResultsAndSplitReceipts() throws Exception {
        Files.writeString(directory.resolve("payload.atto"), """
                define pub module payload as
                  pub define class User as
                    pub val String name;
                    pub val int id;
                  end
                  pub define class Entry as
                    pub val int sequence;
                  end
                end
                """);
        runGuest("import module payload from \"./payload.atto\";\n"
                + BODY.replace("User", "payload.User").replace("Entry", "payload.Entry")
                    .replace("val user_result = await user_task;", "val receipt = user_task.get_ready();\n"
                            + "  val user_result = await receipt;"));
    }

    @Test void rejectMismatchUnresolvedAndNonSendPayloads() {
        for (String body : new String[]{
                "val t = task<Result<Option<User>,String>> { return Ok(Some(1)); }; return 42;",
                "val t = task<Result<Option<User>,String>> { if true then return Ok(None); fi return Ok(Some(1)); }; return 42;",
                "val t = task<Result<Option<Future<int>>,String>> { return Err(\"missing\"); }; return 42;",
                "val t = task<Array<UnknownPayload>> { return new Array<UnknownPayload>(); }; return 42;",
                "val t = task<Array<Entry>> { val arr = new Array<Entry>(); return borrow! arr; }; return 42;",
                "val t = task<Array<Entry>> { val arr = new Array<Entry>(); return take! arr; }; val a = await t; val b = await t; return 42;",
                "val t = task<Result<Array<Entry>,String>> { return Ok(new Array<Entry>()); }; val f = t.get_ready(); val x = await f; val y = await t; return 42;"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(TYPES + "pub susp fnc main(): int { " + body + " }"), body);
        }
    }
}
