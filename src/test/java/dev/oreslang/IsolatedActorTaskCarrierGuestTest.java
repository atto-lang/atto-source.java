package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** A task that an actor starts runs in the pool of that actor. */
@Timeout(120)
final class IsolatedActorTaskCarrierGuestTest {
    @TempDir Path temp;

    private static final String SOURCE = """
            define KIND actor Worker as
              susp receive(ActorMail<int> mail): void {
                val n = mail.value;
                val work = task<int> {
                  stdio.println("task starts");
                  let int x = 1;
                  for (let int i = 0; i < n; set i <- i + 1) { set x <- Integer.rem(x * 31 + i, 1000003); }
                  stdio.println("task ends");
                  return x;
                };
                val got = await work;
                if got >= 0 do stdio.println("done"); fi
              }
            end
            pub susp fnc main(): void {
              val worker = await spawn Worker();
              worker.send(200000);
              stop! worker;
              await worker.get_done();
            }
            """;

    /**
     * Each line that the task printed, with the pool that ran it, without lane and thread numbers.
     * Printing calls the output stream on the thread that runs the task.
     */
    private List<String> linesOfTheTask(String kind) throws Exception {
        Path main = temp.resolve("main.atto");
        Files.writeString(main, SOURCE.replace("KIND ", kind));
        List<String> lines = new CopyOnWriteArrayList<>();
        var out = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] bytes, int offset, int length) {
                super.write(bytes, offset, length);
                String line = new String(bytes, offset, length, StandardCharsets.UTF_8).strip();
                String pool = Thread.currentThread().getName().replaceAll("-?(lane-\\d+-)?\\d+$", "");
                if (line.startsWith("task")) lines.add(line + " on " + pool);
            }
        };
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("task starts\ntask ends\ndone\n", out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
        return lines;
    }

    @Test void theTaskOfAnIsolatedActorRunsOnItsOwnCarrier() throws Exception {
        assertEquals(List.of("task starts on own:Worker", "task ends on own:Worker"), linesOfTheTask("isolated "));
    }

    @Test void theTaskOfASharedActorRunsOnTheSharedCarriers() throws Exception {
        assertEquals(List.of("task starts on ores-shared-actor-dispatcher", "task ends on ores-shared-actor-dispatcher"),
                linesOfTheTask(""));
    }
}
