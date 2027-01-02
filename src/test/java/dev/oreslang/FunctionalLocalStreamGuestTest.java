package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** Actual guest execution through the checked line provider and source-task terminal. */
@Timeout(30)
final class FunctionalLocalStreamGuestTest {
    @TempDir Path directory;
    private static final String SUPPORT = """
            define pub module support as
              pub define class Event as
                pub val String line;
                pub val String level;
              end
              pub fnc decode(String line) -> Event {
                if line eq "bad" do throw! new Error("decode failed"); fi
                if line eq "skip" do return new Event(line, "skip"); fi
                return new Event(line, "keep");
              }
              pub susp fnc lookup(rebind Event event) -> Event {
                if event.level eq "skip" do throw! new Error("filter ran too late"); fi
                await process.sleep_async(1);
                return take! event;
              }
              pub susp fnc pause(rebind Event event, Channel<bool> entered) -> Event {
                writech entered, true;
                await process.sleep_async(10000);
                return take! event;
              }
              pub fnc keep(Event row) -> bool { return row.level eq "keep"; }
              pub fnc bad_predicate(rebind Event row) -> bool { val kept = take! row; return kept.level eq "keep"; }
              pub susp fnc delayed_decode(String line) -> Event {
                await process.sleep_async(1);
                return decode(line);
              }
              pub fnc encode(rebind Event row) -> String { return row.line; }
              pub fnc checked_encode(rebind Event row) -> String {
                // Force a cooperative helper inside the callback's concatenation.
                let int n = 0;
                loop {
                  if n eq 2 do break; fi
                  set n <- n + 1;
                }
                return row.line;
              }
            end
            """;
    private static final String PLAN = """
            import module support from "./support.atto";
            import namespace stream from std.stream;
            susp fnc run(String level) -> int {
              val input = stdio.in.stream();
              val output = input
                |> stream.map(|line| -> support.decode(line))
                |> stream.filter(|event| -> event.level eq level)
                |> stream.map_async(susp |event| -> { return await support.lookup(take! event); })
                |> stream.filter(|row| -> support.keep(row))
                |> stream.map(|row| -> support.encode(take! row));
              await stream.write_lines(output, stdio.out);
              return 0;
            }
            """;

    private static final String RX_PLAN = """
            import module support from "./support.atto";
            import namespace rx from std.rx;
            susp fnc run(String level) -> int {
              val source = rx.Observable.from_ch(stdio.in, strategy: #reliable, capacity: 1, max_bytes: 65536);
              val output = source
                .map(|line| -> support.decode(line))
                .filter(|event| -> event.level eq level)
                .concat_map_async(susp |event| -> { return await support.lookup(take! event); }, max_in_flight: 1)
                .filter(|row| -> support.keep(row))
                .map(|row| -> support.encode(take! row) + "\\n");
              await output.write_to(stdio.out, demand: 1, flush_on_complete: true);
              return 0;
            }
            """;

    private record Run(int exit, String stdout, String stderr) { }

    private Run execute(String main, String input) throws Exception {
        return execute(PLAN, main, input);
    }

    private Run execute(String plan, String main, String input) throws Exception {
        Files.writeString(directory.resolve("support.atto"), SUPPORT);
        Path program = directory.resolve("main.atto");
        Files.writeString(program, plan + main);
        var policy = IsolatePolicy.developer();
        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithInput(program, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output, error);
        return new Run(result.exitStatus(), output.toString(StandardCharsets.UTF_8),
                error.toString(StandardCharsets.UTF_8));
    }

    @Test void onePullPerOutputFilterBeforeAwaitAndEmptyLineIsData() throws Exception {
        Run result = execute("""
                pub susp fnc main() -> int {
                  val status = await run("keep");
                  val eof = readch stdio.in;
                  if eof.is_err() do return 1; fi
                  if (take! eof).unwrap().is_some() do return 2; fi
                  return status + 42;
                }
                """, "alpha\nskip\n\nomega");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("alpha\n\nomega\n", result.stdout());
    }

    @Test void typedCallbackCheckerRejectsAffineFilterAndImplicitSuspendingMap() throws Exception {
        Files.writeString(directory.resolve("support.atto"), SUPPORT);
        Path program = directory.resolve("main.atto");
        for (String invalid : new String[] {
                PLAN.replace("support.keep(row)", "support.bad_predicate(row)"),
                PLAN.replace("support.decode(line)", "support.delayed_decode(line)")
        }) {
            Files.writeString(program, invalid + "pub susp fnc main() -> int { return await run(\"keep\"); }");
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(program, Map.of()));
        }
    }

    @Test void physicalChildCancellationReleasesLeaseAfterAnAwaitedStage() throws Exception {
        String plan = PLAN.replace("run(String level)", "run(String level, Channel<bool> entered)")
                .replace("support.lookup(take! event)", "support.pause(take! event, entered)");
        Run result = execute(plan, """
                susp fnc cancel_run(Channel<bool> entered) -> void {
                  val work = task<int> { return await run("keep", entered); };
                  val ready = readch entered;
                  work.cancel_task();
                  return;
                }
                pub susp fnc main() -> int {
                  val Channel<bool> entered = Channel<bool>.bounded(1);
                  await cancel_run(entered);
                  val next = readch stdio.in;
                  if next.is_err() do return 1; fi
                  val line = (take! next).unwrap();
                  if line.is_none() do return 2; fi
                  if (take! line).unwrap() neq "next" do return 3; fi
                  return 42;
                }
                """, "first\nnext\n");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }

    @Test void ordinaryCallbackFaultReleasesTerminalLeaseAndKeepsNextUnreadLine() throws Exception {
        Run result = execute("""
                pub susp fnc main() -> int {
                  val failed = trap! await run("keep");
                  if failed.is_ok() do return 1; fi
                  val next = readch stdio.in;
                  if next.is_err() do return 2; fi
                  val line = (take! next).unwrap();
                  if line.is_none() do return 3; fi
                  if (take! line).unwrap() neq "next" do return 4; fi
                  return 42;
                }
                """, "bad\nnext\n");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }

    @Test void reliableRxHasExclusiveDemandOrderedAsyncStagesAndRawFlushedOutput() throws Exception {
        Run result = execute(RX_PLAN, """
                pub susp fnc main() -> int {
                  val status = await run("keep");
                  val eof = readch stdio.in;
                  if eof.is_err() do return 1; fi
                  if (take! eof).unwrap().is_some() do return 2; fi
                  return status + 42;
                }
                """, "alpha\nskip\n\nomega");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("alpha\n\nomega\n", result.stdout());
    }

    @Test void rxResumesACooperativeHelperBeforeConcatenating() throws Exception {
        Run result = execute(RX_PLAN.replace("support.encode(", "support.checked_encode("),
                "pub susp fnc main() -> int { return await run(\"keep\"); }", "alpha\nomega");
        assertEquals(0, result.exit(), result.stderr());
        assertEquals("alpha\nomega\n", result.stdout());
    }

    @Test void rxRejectsUnprovedDemandAndPlanEscapes() throws Exception {
        for (String invalid : new String[] {
                RX_PLAN.replace("#reliable", "#drop"),
                RX_PLAN.replace("max_in_flight: 1", "max_in_flight: 2"),
                RX_PLAN.replace("capacity: 1", "capacity: 2"),
                RX_PLAN.replace("demand: 1", "demand: 2"),
                RX_PLAN.replace("flush_on_complete: true", "flush_on_complete: false"),
                RX_PLAN.replace("await output.write_to", "val alias = output; await output.write_to")
        }) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> execute(invalid,
                    "pub susp fnc main() -> int { return await run(\"keep\"); }", "one\n"), invalid);
            assertTrue(failure.toString().contains("E_STREAM_LOCAL_PROFILE"), failure.toString());
        }
    }

    @Test void rxQuotaFailureReleasesSubscriptionWithoutExtraOutput() throws Exception {
        Run result = execute(RX_PLAN.replace("max_bytes: 65536", "max_bytes: 3"), """
                pub susp fnc main() -> int {
                  val failed = trap! await run("keep");
                  if failed.is_ok() do return 1; fi
                  val next = readch stdio.in;
                  val line = (take! next).unwrap();
                  if (take! line).unwrap() neq "next" do return 2; fi
                  return 42;
                }
                """, "😀\nnext\n");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }
}
