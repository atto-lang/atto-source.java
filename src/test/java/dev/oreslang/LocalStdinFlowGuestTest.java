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

@Timeout(30)
final class LocalStdinFlowGuestTest {
    @TempDir Path directory;
    private static final String IMPORT = "import namespace flow from std.flow;\n";
    private static final String BEGIN = """
            val source = flow.Flow.from_stream(stdio.in.stream(), capacity: 1, max_bytes: 65536);
            val subscription = source.subscribe();
            """;
    private record Run(int exit, String stdout, String stderr) { }

    private Run run(String source, String input) throws Exception {
        Path program = directory.resolve("main.atto");
        Files.writeString(program, source);
        var policy = IsolatePolicy.developer();
        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithInput(program, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output, error);
        return new Run(result.exitStatus(), output.toString(StandardCharsets.UTF_8), error.toString(StandardCharsets.UTF_8));
    }

    @Test void noCreditAndDuplicateCreditDoNotConsumeNextLine() throws Exception {
        Run result = run(IMPORT + "pub susp fnc main() -> int {\n" + BEGIN + """
              let int outcome = 42;
              val absent = await subscription.next();
              if absent.is_ok() do set outcome <- 1; fi
              val invalid = subscription.request(0);
              if invalid.is_ok() do set outcome <- 2; fi
              val granted = subscription.request(1);
              if granted.is_err() do set outcome <- 3; fi
              val duplicate = subscription.request(1);
              if duplicate.is_ok() do set outcome <- 4; fi
              val got = await subscription.next();
              val item = (take! got).unwrap();
              if (take! item).unwrap() neq "first" do set outcome <- 5; fi
              await subscription.close();
              val after = readch stdio.in;
              val line = (take! after).unwrap();
              if (take! line).unwrap() neq "second" do set outcome <- 6; fi
              return outcome;
            }
            """, "first\nsecond\n");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }

    @Test void boundedUtf8AndStickyEof() throws Exception {
        Run result = run(IMPORT + "pub susp fnc main() -> int {\n" + BEGIN.replace("65536", "4") + """
              let int outcome = 42;
              val grant = subscription.request(1);
              val item = (take! await subscription.next()).unwrap();
              if (take! item).unwrap() neq "😀" do set outcome <- 1; fi
              val grant2 = subscription.request(1);
              val eof = (take! await subscription.next()).unwrap();
              if eof.is_some() do set outcome <- 2; fi
              val terminal = subscription.request(1);
              if terminal.is_ok() do set outcome <- 3; fi
              await subscription.close();
              return outcome;
            }
            """, "😀\n");
        assertEquals(42, result.exit(), result.stderr());
        Run exceeded = run(IMPORT + "pub susp fnc main() -> int {\n" + BEGIN.replace("65536", "3") + """
              val grant = subscription.request(1);
              val item = await subscription.next();
              val terminal = subscription.request(1);
              await subscription.close();
              if item.is_err() do if terminal.is_err() do return 42; fi fi
              return 1;
            }
            """, "😀\n");
        assertEquals(42, exceeded.exit(), exceeded.stderr());
    }

    @Test void localLoanCannotEscapeOrReadIndependently() throws Exception {
        Map<String, String> invalid = Map.of(
                "val duplicate = subscription;", "E_FLOW_LOCAL_PROFILE",
                "val pending = subscription.next();", "E_FLOW_LOCAL_PROFILE",
                "val duplicate = source.subscribe();", "E_FLOW_LOCAL_PROFILE",
                "val illegal = readch stdio.in;", "stdin retained by open plan",
                "subscription.close();", "E_FLOW_LOCAL_PROFILE",
                "val child = task<int> { val demand = subscription.request(1); return 0; };",
                "line selection plan");
        for (var entry : invalid.entrySet()) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> run(
                    IMPORT + "pub susp fnc main() -> int {\n" + BEGIN + entry.getKey()
                    + "\nawait subscription.close(); return 42;}\n", "x\n"), entry.getKey());
            assertTrue(failure.toString().contains(entry.getValue()), failure.toString());
        }
        RuntimeException moved = assertThrows(RuntimeException.class, () -> run(
                IMPORT + "pub susp fnc main() -> int {\n" + BEGIN
                + "await subscription.close(); val illegal = subscription.request(1); return 42;}\n", "x\n"));
        assertTrue(moved.toString().contains("E_MOVED"), moved.toString());
    }

    @Test void caughtCallbackFaultRetiresLeaseOnCallableExit() throws Exception {
        Run result = run(IMPORT + "susp fnc fault() -> int {\n" + BEGIN + """
              val demand = subscription.request(1);
              val line = await subscription.next();
              throw! new Error("fault after consuming first line");
              await subscription.close();
              return 0;
            }
            pub susp fnc main() -> int {
              val failed = trap! await fault();
              if failed.is_ok() do return 1; fi
              val next = readch stdio.in;
              val item = (take! next).unwrap();
              if (take! item).unwrap() neq "second" do return 2; fi
              return 42;
            }
            """, "first\nsecond\n");
        assertEquals(42, result.exit(), result.stderr());
    }

    @Test void cancellationRetiresExclusiveSubscriptionBeforeParentContinues() throws Exception {
        Run result = run(IMPORT + "susp fnc receive(Channel<bool> ready) -> int {\n" + BEGIN + """
              val demand = subscription.request(1);
              val line = await subscription.next();
              writech ready, true;
              await process.sleep_async(10000);
              await subscription.close();
              return 0;
            }
            susp fnc cancel_receive(Channel<bool> ready) -> void {
              val child = task<int> { return await receive(ready); };
              val entered = readch ready;
              child.cancel_task();
              return;
            }
            pub susp fnc main() -> int {
              val Channel<bool> ready = Channel<bool>.bounded(1);
              await cancel_receive(ready);
              val next = readch stdio.in;
              val item = (take! next).unwrap();
              if (take! item).unwrap() neq "second" do return 1; fi
              return 42;
            }
            """, "first\nsecond\n");
        assertEquals(42, result.exit(), result.stderr());
    }
}
