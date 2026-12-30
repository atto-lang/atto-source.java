package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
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

final class ParameterizedActorStartupGuestTest {
    @TempDir Path temp;

    private static final String PROVIDER = """
            define pub module services as
              define pub serial actor Counter as
                state { let int value = 0; let String label = ""; }
                init(int starting, String label): void using state.write {
                  self.handle_state(critical-write |s| -> {
                    set s.value <- starting;
                    set s.label <- label;
                  });
                }
                receive(ActorMail<int> mail): void using state.read {
                  val value = self.handle_state(critical-read |s| -> s.value);
                  val label = self.handle_state(critical-read |s| -> s.label);
                  self.send(value + mail.value + label.length);
                  self.end();
                }
              end
            end
            """;
    private static final String MAIN = """
            import module services from "./services.atto";
            pub susp fnc main(): void {
              val a = spawn services.Counter(10, "x");
              val b = await spawn services.Counter(20, "yz");
              a.send(1);
              b.send(2);
              await a.get_ready();
              stdio.stdout.write((await a.outputs.next()).value.unwrap().value);
              stdio.stdout.write((await b.outputs.next()).value.unwrap().value);
              await a.get_done();
              await b.get_done();
            }
            """;

    private String run(String provider, String source) throws Exception {
        Files.writeString(temp.resolve("services.atto"), provider);
        Path main = temp.resolve("main.atto");
        Files.writeString(main, source);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void qualifiedImportedActorStartsWithOwnArgumentsBeforeData() throws Exception {
        assertEquals("1224", run(PROVIDER, MAIN));
    }

    @Test void directActorImportAndPrivateCarriers() throws Exception {
        String provider = PROVIDER.replace("define pub module services as\n", "");
        provider = provider.substring(0, provider.lastIndexOf("end"));
        provider = provider.replace("serial actor Counter", "isolated actor Counter");
        String source = MAIN.replace("import module services", "import actor Counter")
                .replace("services.Counter", "Counter");
        assertEquals("1224", run(provider, source));
    }

    @Test void startupCopiesAnExactlyTypedActorReferenceIntoOwnedState() throws Exception {
        String provider = """
                define pub module services as
                  define pub actor Peer as
                    receive(ActorMail<int> mail): void {
                      self.send(mail.value + 1);
                      self.end();
                    }
                  end
                  define pub serial actor Worker as
                    state { let ActorRef<Peer> peer; let int value; }
                    init(ActorRef<Peer> peer, int initial): void using state.write {
                      self.handle_state(critical-write |s| -> {
                        set s.peer <- peer;
                        set s.value <- initial;
                      });
                    }
                    susp receive(ActorMail<int> mail): void using state.read {
                      val peer = self.handle_state(critical-read |s| -> s.peer);
                      val value = self.handle_state(critical-read |s| -> s.value);
                      await peer.get_ready();
                      peer.send(value);
                      await peer.get_done();
                      self.end();
                    }
                  end
                end
                """;
        String source = """
                import module services from "./services.atto";
                pub susp fnc main(): void {
                  val peer = spawn services.Peer();
                  val worker = spawn services.Worker(peer, 41);
                  await worker.get_ready();
                  worker.send(0);
                  stdio.stdout.write((await peer.outputs.next()).value.unwrap().value);
                  await worker.get_done();
                }
                """;
        assertEquals("42", run(provider, source));
    }

    @Test void initializerCannotBeInvokedAgainOrAcceptLoanAuthority() {
        String[][] edits = {
                {"val value = self.handle_state", "self.init(1, \"other\"); val value = self.handle_state", "reserved actor lifecycle hook"},
                {"val value = self.handle_state", "val alias = self.init; val value = self.handle_state", "reserved actor lifecycle hook"},
                {"init(int starting, String label)", "init(int starting, borrow! String label)", "verified immutable scalar or ActorRef"},
                {"init(int starting, String label)", "susp init(int starting, String label)", "requires one private synchronous"}
        };
        for (var edit : edits) {
            String provider = PROVIDER.replace(edit[0], edit[1]);
            var failure = assertThrows(IllegalArgumentException.class, () -> new IncrementalCompiler().compileStrictAtto(
                    Map.of("main.atto", MAIN, "services.atto", provider),
                    Map.of("main.atto", Map.of("./services.atto", "services.atto"))));
            assertTrue(failure.getMessage().contains(edit[2]), failure::getMessage);
        }
    }

    @Test void typedDenials() {
        String[][] controls = {
                {"spawn services.Counter(10, \"x\")", "spawn services.Counter()", "startup arguments"},
                {"spawn services.Counter(10, \"x\")", "spawn services.Counter(true, \"x\")", "actor init argument"},
                {"spawn services.Counter(10, \"x\")", "new services.Counter(10, \"x\")", "actor"},
                {"spawn services.Counter(10, \"x\")", "spawn Counter(10, \"x\")", "spawn target"}
        };
        for (var control : controls) {
            String source = MAIN.replace(control[0], control[1]);
            var failure = assertThrows(IllegalArgumentException.class, () -> new IncrementalCompiler().compileStrictAtto(
                    Map.of("main.atto", source, "services.atto", PROVIDER),
                    Map.of("main.atto", Map.of("./services.atto", "services.atto"))));
            assertTrue(failure.getMessage().contains(control[2]), failure::getMessage);
        }
    }
}
