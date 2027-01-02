package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** When main returns, actors keep working until no work is left (atto-spec, S-68). */
@Timeout(60)
final class ProgramWorkAfterMainTest {
    @TempDir Path folder;

    private List<String> run(String source) throws Exception {
        Path program = Files.writeString(folder.resolve("main.atto"), source);
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals(0, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    /** Relay waits after main has returned. Last has nothing to do then, but it must still take mail. */
    @Test
    void anActorThatWaitedCanStillSendToAnIdleOne() throws Exception {
        List<String> said = run("""
                define actor Last as
                  receive(ActorMail<int> mail): void { stdio.println(to_string(mail.value)); }
                end
                define actor Relay as
                  state { let ActorRef<Last> next; }
                  init(ActorRef<Last> n): void using state.write { self.handle_state(critical-write |s| -> { set s.next <- n; }); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val next = self.handle_state(critical-read |s| -> s.next);
                    if mail.value eq 2 { await sleep(40ms); }
                    next.send(mail.value);
                  }
                end
                pub susp fnc main(): int {
                  val last = await spawn Last();
                  val relay = await spawn Relay(last);
                  relay.send(1); relay.send(2); relay.send(3);
                  return 0;
                }
                """);
        assertEquals(List.of("1", "2", "3"), said.stream().sorted().toList());
    }

    /** The oldest is Home. Parent creates its child later than main creates Third, so Child is the newest. */
    private static final String FAMILY = """
            define actor Home as
              susp receive(ActorMail<int> mail): void { await sleep(20ms); stdio.println("home " + to_string(mail.value)); }
              tear_down(): void { stdio.println("home down"); }
            end
            define actor Child as
              state { let ActorRef<Home> home; }
              init(ActorRef<Home> h): void using state.write { self.handle_state(critical-write |s| -> { set s.home <- h; }); }
              receive(ActorMail<int> mail): void { stdio.println("child " + to_string(mail.value)); }
              %s
            end
            define actor Parent as
              state { let ActorRef<Home> home; }
              init(ActorRef<Home> h): void using state.write { self.handle_state(critical-write |s| -> { set s.home <- h; }); }
              susp receive(ActorMail<int> mail): void using state.read {
                val home = self.handle_state(critical-read |s| -> s.home);
                val child = await spawn Child(home);
                child.send(mail.value);
              }
              tear_down(): void { stdio.println("parent down"); }
            end
            define actor Third as
              receive(ActorMail<int> mail): void { }
              tear_down(): void { stdio.println("third down"); }
            end
            pub susp fnc main(): int {
              val home = await spawn Home();
              val parent = await spawn Parent(home);
              val third = await spawn Third();
              parent.send(1);
              return 0;
            }
            """;

    @Test
    void theNewestActorStopsFirst() throws Exception {
        assertEquals(List.of("child 1", "child down", "third down", "parent down", "home down"),
                run(FAMILY.formatted("tear_down(): void { stdio.println(\"child down\"); }")));
    }

    /** What a tear_down sends is handled, here after a wait, before the next actor stops. */
    @Test
    void aChildHandsItsLastResultToAnOlderActor() throws Exception {
        assertEquals(List.of("child 1", "child down", "home 7", "third down", "parent down", "home down"),
                run(FAMILY.formatted("""
                        tear_down(): void using state.read {
                          stdio.println("child down");
                          val home = self.handle_state(critical-read |s| -> s.home);
                          home.send(7);
                        }""")));
    }

    @Test
    void theNextActorWaitsForATearDownThatWaits() throws Exception {
        assertEquals(List.of("child 1", "child down", "third down", "parent down", "home down"), run(FAMILY.formatted(
                "susp tear_down(): void { await sleep(60ms); stdio.println(\"child down\"); }")));
    }

    /** It started before the other, and a restart does not change that. */
    @Test
    void aRestartedActorKeepsItsPlace() throws Exception {
        assertEquals(List.of("again", "second down", "first down"), run("""
                define actor First as
                  receive(ActorMail<int> mail): void {
                    if mail.value eq 1 { throw! new Error("once"); }
                    stdio.println("again");
                  }
                  tear_down(): void { stdio.println("first down"); }
                end
                define actor Second as
                  receive(ActorMail<int> mail): void { }
                  tear_down(): void { stdio.println("second down"); }
                end
                pub susp fnc main(): int {
                  val first = await spawn First();
                  val second = await spawn Second();
                  first.send(1); first.send(2);
                  return 0;
                }
                """));
    }
}
