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

final class GuardedOwnedStateCallsGuestTest {
    @TempDir Path temp;
    private static final String PROVIDER = """
            define pub module model as
              pub define class Delta as
                pub val int value;
              end
              pub define class CounterStore as
                let int count;
                pub increment(mut self)(int amount): int {
                  set self.count <- self.count + amount;
                  return self.count;
                }
                pub push(mut self)(rebind Delta delta): Result<bool, String> {
                  val kept = take! delta;
                  set self.count <- self.count + kept.value;
                  return Ok(true);
                }
                pub owned_snapshot(): Array<Delta> {
                  val mut Array<Delta> result = new Array<Delta>();
                  for (let int index = 0; index < self.count; set index <- index + 1) {
                    result.add(new Delta(index));
                  }
                  return take! result;
                }
                pub snapshot(): Array<int> {
                  val mut Array<int> result = new Array<int>();
                  for (let int index = 0; index < self.count; set index <- index + 1) {
                    result.add(index);
                  }
                  return take! result;
                }
              end
              pub fnc snapshot_of(CounterStore store): Array<int> {
                return store.snapshot();
              }
            end
            """;
    private static final String MAIN = """
            import module model from "./model.atto";
            define serial actor Worker as
              state { let model.CounterStore store; }
              init(int initial): void using state.write {
                val store = new model.CounterStore(initial);
                self.handle_state(critical-write |s| -> { set s.store <- take! store; });
              }
              receive(ActorMail<int> mail): void using state.read, state.write {
                val int amount = mail.value;
                val count = self.handle_state(critical-write |s| -> s.store.increment(amount));
                val snapshot = self.handle_state(critical-read |s| -> s.store.snapshot());
                self.send(count + snapshot.size);
                self.end();
              }
            end
            pub susp fnc main(): void {
              val worker = await spawn Worker(20);
              worker.send(1);
              stdio.stdout.write((await worker.outputs.next()).value.unwrap().value);
              await worker.get_done();
            }
            """;

    @Test void actualReadWriteAndIndependentOwnedSnapshot() throws Exception {
        run(MAIN);
    }

    @Test void qualifiedFunctionBorrowsStateAndReturnsFreshArray() throws Exception {
        run(MAIN.replace("s.store.snapshot()", "model.snapshot_of(borrow! s.store)"));
    }

    @Test void nestedImportedMethodResolvesItsOwnModuleNominals() throws Exception {
        Files.writeString(temp.resolve("batch.atto"), """
                import module model from "./model.atto";
                define pub module batch as
                  pub fnc collect(model.CounterStore store): Array<model.Delta> {
                    return store.owned_snapshot();
                  }
                end
                """);
        run(MAIN.replace("import module model from \"./model.atto\";",
                         "import module model from \"./model.atto\"; import module batch from \"./batch.atto\";")
                .replace("s.store.snapshot()", "batch.collect(borrow! s.store)"));
    }

    @Test void guardedMethodConsumesOwnedOuterArgument() throws Exception {
        String source = MAIN.replace("val count = self.handle_state(critical-write |s| -> s.store.increment(amount));",
                """
                val delta = new model.Delta(amount);
                val admitted = self.handle_state(critical-write |s| -> s.store.push(take! delta));
                val count = 21;
                """);
        run(source);
        reject(PROVIDER, source.replace("val count = 21;", "val count = delta.value;"), "E_MOVED");
        reject(PROVIDER, source.replace("take! delta", "borrow! delta"), "take!");
    }

    private void run(String source) throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        Files.writeString(temp.resolve("model.atto"), PROVIDER);
        var out = new ByteArrayOutputStream(); var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("42", out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test void invalidGuardEffectsOrAuthority() {
        String[][] invalid = {
                {"critical-write |s| -> s.store.increment", "critical-read |s| -> s.store.increment", "guarded read"},
                {"critical-write |s| -> s.store.increment(amount)", "critical-write |s| -> s.store.increment(await task<int> { return 1; })", "stable outer"},
                {"critical-read |s| -> s.store.snapshot()", "critical-read |s| -> s.store", "direct copied field"}
        };
        for (var edit : invalid) reject(PROVIDER, MAIN.replace(edit[0], edit[1]), edit[2]);
        reject(PROVIDER.replace("set self.count <- self.count + amount;", "stdio.stdout.write(\"bad\");"), MAIN, "guarded call");
        reject(PROVIDER.replace("pub increment(mut self)", "pub susp increment(mut self)"), MAIN, "guarded call");
    }

    private static void reject(String provider, String source, String expected) {
        var ex = assertThrows(IllegalArgumentException.class, () -> new IncrementalCompiler().compile(
                Map.of("main.atto", source, "model.atto", provider),
                Map.of("main.atto", Map.of("./model.atto", "model.atto"))));
        assertTrue(ex.getMessage().contains(expected), ex::getMessage);
    }
}
