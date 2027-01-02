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
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** A state block holds every type that an actor may own, not only numbers and text. */
@Timeout(120)
final class ActorStateBlockTypesGuestTest {
    @TempDir Path temp;

    private int run(String program, ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
    }

    private void check(String program, int status, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int actual = run(program, out, err);
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(status, actual);
    }

    private void refused(String program, String reason) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> run(program, new ByteArrayOutputStream(), new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains(reason), failure::getMessage);
    }

    @Test void anEnumIsUndoneWhenAStepFails() throws Exception {
        check("""
                define enum Level { Low, High { by: int } }
                define actor Worker as
                  state { let Level level = Level.Low; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    val before = self.handle_state(critical-read |s| -> s.level);
                    val next = Level.High { by: n };
                    self.handle_state(critical-write |s| -> { s.level = next; });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(match before over on Level.Low -> "low", on Level.High { by } -> "high " + to_string(by) end);
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2); w.send(3);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("low", "high 1"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void anActorRefFromInitSurvivesARestart() throws Exception {
        check("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Worker as
                  state { let ActorRef<Sink> k; let int base = 10; }
                  init(ActorRef<Sink> sink): void using state.write { self.handle_state(critical-write |s| -> { s.k = sink; }); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 2 do throw! new Error("two"); fi
                    val k = self.handle_state(critical-read |s| -> s.k);
                    k.send(n + self.handle_state(critical-read |s| -> s.base));
                  }
                end
                pub susp fnc main(): int {
                  val sink = spawn Sink(); val w = spawn Worker(sink);
                  w.send(1); w.send(2); w.send(3);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("sink 11", "sink 13"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void anActorWithAnArrayGoesOnAfterAFailure() throws Exception {
        check("""
                
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.a.add(n); });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.a.size));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2); w.send(3);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1", "2"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void receivesOverlapWhileOneWaits() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> seen = new Array<int>(); let double d = 0.5; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.seen.add(n); s.d = s.d + 1.0; });
                    await process.sleep_async(100);
                    val bool both = self.handle_state(critical-read |s| -> s.seen.size == 2 and s.d == 2.5);
                    stdio.println(to_string(both));
                  }
                end
                pub susp fnc main(): int { val w = spawn Worker(); w.send(1); w.send(2); await process.sleep_async(500); return 0; }
                """, 0, List.of("true", "true"), List.of());
    }

    @Test void anIsolatedActorHoldsAnEnum() throws Exception {
        check("""
                define enum Level { Low, High { by: int, note: String } }
                define isolated actor Meter as
                  state { let Level level = Level.Low; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val n = mail.value;
                    val next = Level.High { by: n, note: "up" }; self.handle_state(critical-write |s| -> { s.level = next; });
                    val now = self.handle_state(critical-read |s| -> s.level);
                    stdio.println(match now over on Level.Low -> "low", on Level.High { note } -> note end);
                  }
                end
                pub susp fnc main(): int { val m = await spawn Meter(); m.send(7); await process.sleep_async(80); return 42; }
                """, 42, List.of("up"), List.of());
    }

    @Test void tearDownReadsTheState() throws Exception {
        check("""
                define enum Level { Low, High { by: int, note: String } }
                define actor Sum as
                  state { let int total = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val n = mail.value;
                    self.handle_state(critical-write |s| -> { s.total = s.total + n; });
                  }
                  tear_down(): void using state.read { stdio.println("total " + to_string(self.handle_state(critical-read |s| -> s.total))); }
                end
                define isolated actor Relay as
                  state { let ActorRef<Sum> sum; let Level level = Level.Low; let int seen = 0; }
                  init(ActorRef<Sum> to, Level first): void using state.write {
                    self.handle_state(critical-write |s| -> { s.sum = to; s.level = first; });
                  }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val n = mail.value;
                    self.handle_state(critical-write |s| -> { s.seen = s.seen + 1; });
                    val sum = self.handle_state(critical-read |s| -> s.sum);
                    val level = self.handle_state(critical-read |s| -> s.level);
                    sum.send(match level over on Level.Low -> 0, on Level.High { by } -> n * by end);
                  }
                end
                pub susp fnc main(): int {
                  val sum = spawn Sum();
                  val relay = spawn Relay(sum, Level.High { by: 10, note: "x" });
                  relay.send(1); relay.send(2);
                  stop! relay; await relay.get_done();
                  stop! sum; await sum.get_done();
                  return 42;
                }
                """, 42, List.of("total 30"), List.of());
    }

    @Test void tearDownChangesTheState() throws Exception {
        check("""
                define actor Worker as
                  state { let int count = 0; let String name = "none"; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val n = mail.value;
                    self.handle_state(critical-write |s| -> { s.count = s.count + n; s.name = "worker"; });
                  }
                  tear_down(): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { s.count = s.count + 100; });
                    stdio.println(self.handle_state(critical-read |s| -> s.name));
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.count)));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2);
                  stop! w; await w.get_done();
                  return 0;
                }
                """, 0, List.of("worker", "103"), List.of());
    }

    @Test void tearDownReadsABlockWithAnEnum() throws Exception {
        check("""
                define enum Level { Low, High { by: int } }
                define actor Worker as
                  state { let Level level = Level.Low; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val next = Level.High { by: mail.value };
                    self.handle_state(critical-write |s| -> { s.level = next; });
                  }
                  tear_down(): void using state.read {
                    val last = self.handle_state(critical-read |s| -> s.level);
                    stdio.println("ended at " + to_string(match last over on Level.Low -> 0, on Level.High { by } -> by end));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2);
                  stop! w; await w.get_done();
                  return 0;
                }
                """, 0, List.of("ended at 2"), List.of());
    }

    @Test void aGuardStoresAValueWithAnArrow() throws Exception {
        check("""
                define enum Level { Low, High { by: int } }
                define actor Worker as
                  state { let Level level = Level.Low; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    val next = Level.High { by: n };
                    self.handle_state(critical-write |s| -> { set s.level <- next; });
                    if n == 2 do throw! new Error("two"); fi
                    val now = self.handle_state(critical-read |s| -> s.level);
                    stdio.println(match now over on Level.Low -> "low", on Level.High { by } -> "high " + to_string(by) end);
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2); w.send(3);
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("high 1", "high 3"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aFieldIsReachedOnlyThroughAGuard() {
        refused("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read { stdio.println(self.a.size); }
                end
                pub fnc main(): int { return 0; }
                """, "E_SEALED");
    }

    @Test void writingNeedsTheWriteClause() {
        refused("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read { self.handle_state(critical-write |s| -> { s.a.add(1); }); }
                end
                pub fnc main(): int { return 0; }
                """, "E_STATE_EFFECT");
    }

    @Test void aBlockDoesNotMixWithPlainFields() {
        refused("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  let int other = 0;
                  receive(ActorMail<int> mail): void { stdio.println("x"); }
                end
                pub fnc main(): int { return 0; }
                """, "E_ACTOR_FIELD: actor 'Worker' has the plain field 'other'");
    }

    /** A plain field could start without a value too. */
    @Test void initOrOnStartSetsAFieldWithoutAStartValue() throws Exception {
        for (String kind : List.of("actor", "serial actor", "isolated actor")) {
            check("""
                    define %s Ledger as
                      state { let int count; let String name; }
                      init(int first): void { self.handle_state(critical-write |s| -> { set s.count <- first; set s.name <- "n"; }); }
                      receive(ActorMail<int> mail): void {
                        self.handle_state(critical-write |s| -> { set s.count <- s.count + mail.value; });
                        stdio.println(self.handle_state(critical-read |s| -> s.name) + to_string(self.handle_state(critical-read |s| -> s.count)));
                      }
                    end
                    pub susp fnc main(): int {
                      val a = spawn Ledger(40); a.send(2); a.send(1);
                      stop! a; await a.get_done();
                      return 42;
                    }
                    """.formatted(kind), 42, List.of("n42", "n43"), List.of());
        }
        refused("""
                define actor Ledger as
                  state { let int count; }
                  receive(ActorMail<int> mail): void { stdio.println("x"); }
                end
                pub fnc main(): int { return 0; }
                """, "needs a literal initializer");
    }

    @Test void theTypeOfAStartValueIsChecked() {
        refused("""
                define actor Ledger as
                  state { let Map<int,int> x = 1; }
                  receive(ActorMail<int> mail): void using state.read { stdio.println("x"); }
                end
                pub fnc main(): int { return 0; }
                """, "expected Named[name=Map");
    }

    @Test void tearDownThatWaitsReadsState() throws Exception {
        check("""
                define actor Worker as
                  state { let int count = 0; }
                  receive(ActorMail<int> mail): void using state.write {
                    self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                  }
                  susp tear_down(): void using state.read {
                    await process.sleep_async(1);
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.count)));
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  w.send(1);
                  return 0;
                }
                """, 0, List.of("1"), List.of());
    }

    @Test void anArrayIsNotLentToTheState() {
        refused("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val Array<int> b = new Array<int>(); b.add(1);
                    self.handle_state(critical-write |s| -> { set s.a <- b; });
                    b.add(2);
                    stdio.println(self.handle_state(critical-read |s| -> s.a.size));
                  }
                end
                pub susp fnc main(): int { val w = spawn Worker(); w.send(1); await process.sleep_async(100); return 0; }
                """, "E_MOVE_UNPROVEN");
    }
}
