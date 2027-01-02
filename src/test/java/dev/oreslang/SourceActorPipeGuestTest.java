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
final class SourceActorPipeGuestTest {
    @TempDir Path directory;

    private static final String SUPPORT = """
            define pub module support as
              pub define class Event as
                pub val String line;
              end
              pub fnc encode(rebind Event event) -> String {
                let int n = 0;
                loop {
                  if n eq 128 do break; fi
                  set n <- n + 1;
                }
                return event.line + "\\n";
              }
            end
            """;

    private static final String STAGES = """
            import module support from "./support.atto";
            define serial actor Decode receives String emits support.Event as
              susp receive(ActorMail<String> mail): void {
                if mail.value eq "bad" do throw! new Error("decode failed"); fi
                await emit(new support.Event(mail.value));
              }
            end

            define serial actor Encode receives support.Event emits String as
              susp receive(ActorMail<support.Event> mail): void {
                if mail.value.line neq "skip" do
                  await process.sleep_async(1);
                  await emit(support.encode(take! mail.value));
                fi
              }
            end
            """;

    private static final String MAIN = """
            pub susp fnc main() -> int {
              val decoder = spawn Decode() with { supervisor = workers; resources { mailbox_capacity = 1; } };
              val encoder = spawn Encode() with { supervisor = workers; resources { mailbox_capacity = 1; } };
              val setup = stdio.in.stream() pipe decoder pipe Stream.buffered<support.Event>(1) pipe encoder pipe stdio.out;
              if setup.is_err() do return 2; fi
              val graph = (take! setup).unwrap();
              val completion = await graph.get_done();
              if completion.is_err() do return 3; fi
              stop! decoder;
              stop! encoder;
              await decoder.get_done();
              await encoder.get_done();
              return 42;
            }
            """;

    private record Run(int exit, String stdout, String stderr) {}

    private Run execute(String source, String input) throws Exception {
        Files.writeString(directory.resolve("support.atto"), SUPPORT);
        Path program = directory.resolve("main.atto");
        Files.writeString(program, source);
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

    @Test void actualNominalTransferBoundedMailboxAndDrain() throws Exception {
        Run result = execute(STAGES + MAIN, "one\nskip\n\ntwo");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("one\n\ntwo\n", result.stdout());
    }

    @Test void reuseOfMovedMailPayloadAndWrongPortRejectBeforeExecution() {
        for (String invalid : new String[] {
                STAGES.replace("await emit(support.encode(take! mail.value));",
                        "await emit(support.encode(take! mail.value)); await emit(support.encode(take! mail.value));") + MAIN,
                STAGES + MAIN.replace("Stream.buffered<support.Event>(1)", "Stream.buffered<String>(1)"),
                STAGES + MAIN.replace("Stream.buffered<support.Event>(1)", "Stream.buffered<support.Event>(2)")
        }) {
            assertThrows(IllegalArgumentException.class, () -> execute(invalid, "one\n"));
        }
    }

    @Test void asynchronousStageFailureCannotTurnIntoSuccessfulDrain() throws Exception {
        Run result = execute(STAGES + MAIN, "bad\nafter");
        assertNotEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }

    @Test void failureDuringImportedCooperativeFunctionPhysicallyRetiresPrefixStage() throws Exception {
        Run result = execute(STAGES + MAIN, "one\nbad\nafter");
        assertNotEquals(42, result.exit(), result.stderr());
        assertTrue(result.stdout().isEmpty() || result.stdout().equals("one\n"), result.stdout());
    }

    @Test void aStageWithoutASupervisorFailsThePipeToo() throws Exception {
        String main = MAIN.replace(" with { supervisor = workers; resources { mailbox_capacity = 1; } }", "")
                .replace("pipe Stream.buffered<support.Event>(1) ", "");
        assertFalse(main.contains("workers") || main.contains("buffered"));
        assertEquals(new Run(42, "one\n", ""), execute(STAGES + main, "one"));
        Run result = execute(STAGES + main, "bad\nafter");
        assertEquals(3, result.exit(), result.stderr());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().contains("actor Decode ended after a failure: decode failed"), result.stderr());
    }

    @Test void repeatedPhysicalAliasFailsSetupWithoutSealingOtherGraph() throws Exception {
        String source = """
                define serial actor Forward receives String emits String as
                  susp receive(ActorMail<String> mail): void {
                    await emit(mail.value + "\\n");
                  }
                end
                pub susp fnc main() -> int {
                  val first = spawn Forward() with { supervisor = workers; resources { mailbox_capacity = 1; } };
                  val alias = first;
                  val rejected = stdio.in.stream() pipe first pipe alias pipe stdio.out;
                  if rejected.is_ok() do return 2; fi
                  val setup = stdio.in.stream() pipe first pipe stdio.out;
                  if setup.is_err() do return 3; fi
                  val graph = (take! setup).unwrap();
                  val completion = await graph.get_done();
                  if completion.is_err() do return 4; fi
                  stop! first;
                  await first.get_done();
                  return 42;
                }
                """;
        Run result = execute(source, "one\ntwo");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("one\ntwo\n", result.stdout());
    }
}
