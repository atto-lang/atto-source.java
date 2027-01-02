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

final class SealedOwnedStateGuestTest {
    @TempDir Path temp;

    private static final String BOX = """
            define pub class CellValue as
              pub val int value;
            end
            """;
    private static final String ACTOR = """
            import class CellValue from "./box.atto";
            define serial actor Worker as
              state { let CellValue item; let Option<CellValue> saved = None; let int turns = 0; }
              on_start(): void using state.write {
                val box = new CellValue(40);
                self.handle_state(critical-write |s| -> {
                  set s.item <- take! box;
                });
              }
              receive(ActorMail<int> mail): void using state.read, state.write {
                val next = new CellValue(mail.value);
                val prev = self.handle_state(critical-write |s| -> {
                  val old = take! s.item;
                  set s.item <- take! next;
                  return take! old;
                });
                val value = prev.value;
                self.handle_state(critical-write |s| -> {
                  set s.saved <- Some(take! prev);
                  set s.turns <- 1;
                });
                val prior = self.handle_state(critical-write |s| -> {
                  val old = take! s.saved;
                  set s.saved <- None;
                  return take! old;
                });
                val restored = (take! prior).unwrap();
                val turns = self.handle_state(critical-read |s| -> s.turns);
                self.send(restored.value + value - 40 + turns);
                self.end();
              }
            end
            """;
    @Test void realOwnerExchangeAndOptionRetirement() throws Exception {
        String source = ACTOR + """
                pub async routine main(): void {
                  val a = spawn Worker();
                  val b = spawn Worker();
                  await a.get_ready();
                  await b.get_ready();
                  a.send(20);
                  b.send(30);
                  stdio.stdout.write((await a.outputs.next()).value.unwrap().value);
                  stdio.stdout.write((await b.outputs.next()).value.unwrap().value);
                  await a.get_done();
                  await b.get_done();
                }
                """;
        Path file = temp.resolve("main.atto");
        Files.writeString(temp.resolve("box.atto"), BOX);
        Files.writeString(file, source);
        var out = new ByteArrayOutputStream(); var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("4141", out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test void copiedActorReferenceDoesNotTransferPeerAuthority() throws Exception {
        String source = """
                define actor Peer as
                  receive(ActorMail<int> mail): void {
                    self.send(mail.value + 1);
                    self.end();
                  }
                end
                define serial actor Worker as
                  state { let ActorRef<Peer> peer; let int value; }
                  on_start(): void using state.write {
                    val peer = spawn Peer();
                    self.handle_state(critical-write |s| -> {
                      set s.peer <- peer;
                      set s.value <- 41;
                    });
                  }
                  susp receive(ActorMail<int> mail): void using state.read {
                    val peer = self.handle_state(critical-read |s| -> s.peer);
                    val again = self.handle_state(critical-read |s| -> s.peer);
                    val value = self.handle_state(critical-read |s| -> s.value);
                    await peer.get_ready();
                    again.send(value);
                    self.send((await peer.outputs.next()).value.unwrap().value);
                    await peer.get_done();
                    self.end();
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send(0);
                  stdio.stdout.write((await worker.outputs.next()).value.unwrap().value);
                  await worker.get_done();
                }
                """;
        Path file = temp.resolve("refs.atto");
        Files.writeString(file, source);
        var out = new ByteArrayOutputStream(); var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("42", out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test void guardDenials() throws Exception {
        String[][] edits = {
                {"set s.item <- take! box;", "set s.item <- box;", "explicit take!"},
                {"set s.item <- take! next;", "", "must be replaced"},
                {"return take! old;", "return old;", "only direct transfers"},
                {"val value = prev.value;", "val value = next.value;", "E_MOVED"},
                {"set s.turns <- 1;", "set s.turns <- 1; rt cooperate;", "only direct transfers"},
                {"critical-read |s| -> s.turns", "critical-read |s| -> s.item", "direct copied field"},
                {"define serial actor Worker", "define actor Worker", "not allowed inside handle_state"},
                {"set s.item <- take! box;", "set s.saved <- None;", "unconditional startup"},
                {"set s.turns <- 1;", "set s.turns <- false;", "sealed state capture"},
                {"set s.saved <- Some(take! prev);", "set s.saved <- Some(borrow! prev);", "explicit take!"},
                {"set s.item <- take! next;", "set s.item <- take! next; set s.saved <- Some(take! next);", "E_MOVED"},
                {"val value = prev.value;", "val value = self.item.value;", "unknown ordinary actor field"}
        };
        for (var edit : edits) {
            String source = ACTOR.replace(edit[0], edit[1]) + "pub fnc main(): int { return 42; }";
            var compiler = new dev.oreslang.compiler.IncrementalCompiler();
            var failure = assertThrows(IllegalArgumentException.class, () -> compiler.compileStrictAtto(
                    Map.of("main.atto", source, "box.atto", BOX), Map.of("main.atto", Map.of("./box.atto", "box.atto"))), source);
            assertTrue(failure.getMessage().contains(edit[2]), failure::getMessage);
        }
    }

    @Test void serialScalarStartupAndIndependentSnapshot() throws Exception {
        Files.writeString(temp.resolve("peers.atto"), """
                define pub module peers as
                define pub serial actor Peer as
                  receive(ActorMail<int> mail): void {}
                end
                end
                """);
        Files.writeString(temp.resolve("snap.atto"), """
                import module peers from "./peers.atto";
                define pub module snap as
                  pub define class Snapshot as
                  pub val ActorRef<peers.Peer> peer;
                  pub val bool enabled;
                end
                end
                """);
        String source = """
                import module peers from "./peers.atto";
                import module snap from "./snap.atto";
                define serial actor Filter as
                  state { let String level; }
                  init(String level) using state.write {
                    self.handle_state(critical-write |s| -> { set s.level <- level; });
                  }
                  receive(ActorMail<String> mail): void using state.read {
                    val accepted = self.handle_state(critical-read |s| -> mail.value eq s.level);
                    if accepted do stdio.stdout.write("4"); fi
                  }
                end
                define serial actor Stage as
                  state { let ActorRef<peers.Peer> peer; let bool enabled; }
                  init(ActorRef<peers.Peer> peer, bool enabled) using state.write {
                    self.handle_state(critical-write |s| -> {
                      set s.peer <- peer;
                      set s.enabled <- enabled;
                    });
                  }
                  receive(ActorMail<int> mail): void using state.read {
                    val refs = self.handle_state(critical-read |s| -> new snap.Snapshot(s.peer,s.enabled));
                    if refs.enabled do stdio.stdout.write("2"); fi
                  }
                end
                pub susp fnc main() -> int {
                  val stage_one = await spawn Filter("info");
                  stage_one.send("error");
                  stage_one.send("info");
                  stop! stage_one;
                  await stage_one.get_done();
                  val peer = await spawn peers.Peer();
                  val stage_two = await spawn Stage(peer, true);
                  stage_two.send(1);
                  stop! stage_two;
                  await stage_two.get_done();
                  stop! peer;
                  await peer.get_done();
                  return 42;
                }
                """;

        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                dev.oreslang.runtime.RuntimePermissions.denyAll(),
                dev.oreslang.runtime.PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err).exitStatus();
        assertEquals(42, status, err.toString(StandardCharsets.UTF_8));
        assertEquals("42", out.toString(StandardCharsets.UTF_8));
        for (String bad : new String[] {
                source.replace("set s.level <- level;", ""),
                source.replace("s.peer,s.enabled", "s.peer,s"),
                source.replace("s.peer,s.enabled", "s.peer,mail.value"),
                source.replace("mail.value eq s.level", "mail.value eq s")}) {
            Files.writeString(entry, bad);
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry, Map.of()));
        }
    }
}
