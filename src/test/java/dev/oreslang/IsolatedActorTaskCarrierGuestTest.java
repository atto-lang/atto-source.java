package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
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
                  let int x = 1;
                  for (let int i = 0; i < n; set i <- i + 1) { set x <- Integer.rem(x * 31 + i, 1000003); }
                  return x;
                };
                val got = await work;
                if got >= 0 do stdio.println("done"); fi
              }
            end
            pub susp fnc main(): void {
              val worker = await spawn Worker();
              worker.send(2000000);
              stop! worker;
              await worker.get_done();
            }
            """;

    /** The pools, without lane and thread numbers, in which the task's loop was seen. */
    private Set<String> poolsOfTheLoop(String kind) throws Exception {
        Path main = temp.resolve("main.atto");
        Files.writeString(main, SOURCE.replace("KIND ", kind));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var failure = new AtomicReference<Throwable>();
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        Thread program = new Thread(() -> {
            try {
                LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                        Set.of(), Map.of(), out, err);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        program.start();
        Set<String> pools = new TreeSet<>();
        while (program.isAlive()) {
            Thread.getAllStackTraces().forEach((thread, stack) -> {
                if (before.contains(thread)) return;
                for (StackTraceElement frame : stack) {
                    // Only a task or actor turn evaluates a loop in this program.
                    if (frame.getClassName().startsWith("dev.oreslang.nodes.")
                            && frame.getMethodName().toLowerCase(java.util.Locale.ROOT).contains("loop")) {
                        pools.add(thread.getName().replaceAll("-?(lane-\\d+-)?\\d+$", ""));
                        return;
                    }
                }
            });
            program.join(5);
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals("done\n", out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        return pools;
    }

    @Test void theTaskOfAnIsolatedActorRunsOnItsOwnCarrier() throws Exception {
        assertEquals(Set.of("own:Worker"), poolsOfTheLoop("isolated "));
    }

    @Test void theTaskOfASharedActorRunsOnTheSharedCarriers() throws Exception {
        assertEquals(Set.of("ores-shared-actor-dispatcher"), poolsOfTheLoop(""));
    }
}
