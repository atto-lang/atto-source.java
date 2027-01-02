package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ActorUpgrade.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An object that waits in the mailbox while its receiver gets new code (spec ch. 27
 * rule 19). The new code reads it only if its class has the same fields there.
 */
@Timeout(120)
final class ObjectMailUpgradeGuestTest {
    private static final String TYPES = """
            define pub class Part as
              pub let int size;
            end
            define pub class Job as
              pub let int wait;
              pub let mut Part part;
              pub let Option<Part> spare;
              pub grow(): int { set self.part.size <- self.part.size + 1; return self.part.size; }
            end
            """;

    private static String desk(String types, int version) {
        return """
                import class Job from './%1$s';
                import class Part from './%1$s';
                define serial actor Desk receives Job as
                  state { let int count = 0; }
                  async receive(ActorMail<Job> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { set s.count <- s.count + 1; });
                    val int wait = mail.value.wait;
                    if wait > 0 do self.send("waiting"); await process.sleep_async(wait); fi
                    let mut job = take! mail.value;
                    val int size = job.grow();
                    self.send("v%2$d " + to_string(size) + " " + to_string(self.handle_state(critical-read |s| -> s.count)));
                  }
                end
                define actor Relay as
                  receive(ActorMail<ActorRef<Desk>> mail): void {
                    mail.value.send(new Job(300, new Part(1), None));
                    mail.value.send(new Job(0, new Part(2), Some(new Part(3))));
                  }
                end
                pub routine main(): void { return; }
                """.formatted(types, version);
    }

    private static List<String> answers(ActorRuntime.ActorRef<Object> ref, int count) throws Exception {
        List<String> said = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var next = ref.outputs().next().get(60, TimeUnit.SECONDS);
            assertFalse(next.done(), "the actor ended after " + said);
            said.add((String) next.value().value());
        }
        return said;
    }

    private static ActorRuntime.ActorRef<Object> spawn(AttoActorCohortGuestTest.Host host,
            ActorRuntime.ActorCodeExecutor code, String type) throws Exception {
        ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, type);
        host.spawned.add(ref);
        ref.ready().get(30, TimeUnit.SECONDS);
        return ref;
    }

    /** The first job waits in v1; the second is in the mailbox when the upgrade starts. */
    private static List<String> upgradeWithAJobWaiting(String newTypes) throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            host.link("types-v1.atto", TYPES);
            host.link("types-v2.atto", newTypes);
            var one = host.link("desk-v1.atto", desk("types-v1.atto", 1));
            var two = host.link("desk-v2.atto", desk("types-v2.atto", 2));
            var desk = spawn(host, one, "Desk");
            spawn(host, one, "Relay").send(desk);
            assertEquals(List.of("waiting"), answers(desk, 1));
            var upgrade = desk.upgrade(ActorUpgrade.source_checkpoint(two).drain_deadline(Duration.ofSeconds(30)));
            List<String> said = answers(desk, 2);
            assertEquals(Outcome.COMMITTED, upgrade.get(30, TimeUnit.SECONDS).outcome());
            return said;
        }
    }

    @Test
    void theNewCodeReadsAWaitingObjectOfAnUnchangedClass() throws Exception {
        assertEquals(List.of("v1 2 1", "v2 3 2"), upgradeWithAJobWaiting("// Another file, the same fields.\n" + TYPES));
    }

    /** The old code handles it, also if only the class of a field has changed. */
    @Test
    void anObjectOfAChangedClassStaysWithTheOldCode() throws Exception {
        assertEquals(List.of("v1 2 1", "v1 3 2"),
                upgradeWithAJobWaiting(TYPES.replace("pub let int size;", "pub let int size;\n  pub let int more = 0;")));
    }
}
