package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ExplicitSourceWorkersGuestTest {
    @TempDir Path temp;

    private static final String GUEST = """
            define serial actor Step as
              receive(ActorMail<int> mail): void {
                self.send(mail.value + 1);
                self.end();
              }
            end
            pub async routine main(): void {
              val first = spawn Step() under workers;
              await first.get_ready();
              val second = spawn Step() with { supervisor = workers; resources { mailbox_capacity = 1; } };
              await second.get_ready();
              first.send(40);
              val mid = (await first.outputs.next()).value.unwrap();
              second.send(mid.value);
              val result = (await second.outputs.next()).value.unwrap();
              stdio.stdout.write(result.value);
              await first.get_done();
              await second.get_done();
            }
            """;

    @Test void startFieldsReachAnActorUnderAnExplicitSupervisor(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, """
                define actor Worker as
                  init { int seed; int step; }
                  state { let int count; }
                  on_start(): void {
                    const data = self.take_init();
                    self.handle_state(critical-write |s| -> { s.count = data.seed + data.step; });
                    return;
                  }
                  receive(ActorMail<String> mail): void {
                    self.send(self.handle_state(critical-read |s| -> s.count));
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Worker() with { supervisor = workers; init { step = 2; seed = 40; } };
                  await worker.get_ready();
                  worker.send("go");
                  val answer = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(answer.value);
                  await worker.get_done();
                }
                """);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, errors);
        assertEquals("42", output.toString(StandardCharsets.UTF_8), errors.toString(StandardCharsets.UTF_8));
    }

    @Test void explicitWorkersShareOneLifecycleAndRetireOnLinkedExit() throws Exception {
        Path file = temp.resolve("main.atto");
        Files.writeString(file, GUEST);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, errors);
        assertEquals("42", output.toString(StandardCharsets.UTF_8), errors.toString(StandardCharsets.UTF_8));
    }

    @Test void admissionChecksSupervisorAndNeverDiscardsAnOption() throws Exception {
        Path file = temp.resolve("main.atto");
        for (String source : new String[] {
                GUEST.replace("under workers", "under absent"),
                GUEST.replace("val first", "val workers = 1; val first"),
                GUEST.replace("supervisor = workers;", ""),
                GUEST.replace("supervisor = workers;", "supervisor = workers; supervisor = workers;"),
                GUEST.replace("supervisor = workers;", "supervisor = another;"),
                GUEST.replace("capacity = 1", "capacity = 0"),
                GUEST.replace("capacity = 1", "capacity = 2147483648"),
                GUEST.replace("capacity = 1", "capacity = compute()") }) {
            Files.writeString(file, source);
            var error = assertThrows(IllegalArgumentException.class,
                    () -> LinkedProgramRunner.validate(file, Map.of()), source);
            assertTrue(error.getMessage().contains("E_SUPERVISOR_")
                    || error.getMessage().contains("E_SPAWN_OPTION"), error::getMessage);
        }
    }
}
