package dev.oreslang.compiler;

import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class StaticAotScalarProvenanceTest {
    @TempDir Path root;

    private Path source(String name, String text) throws Exception {
        return Files.writeString(root.resolve(name), text);
    }

    @Test
    void exactGuardResultAndBuiltinClockProveIntSourceWidth() throws Exception {
        Path entry = source("good.atto", """
                define actor Counter as
                  state { let int count = 0; }
                  susp receive(ActorMail<String> mail): void using state.write {
                    val int increment = 1;
                    val count = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + increment;
                      return s.count;
                    });
                    val int started = process.monotonic_ns();
                    val int ended = process.monotonic_ns();
                    val int elapsed = ended - started;
                    if count eq 1 do self.end(); fi
                    return;
                  }
                end
                """);
        assertDoesNotThrow(() -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }

    @Test
    void narrowerNumericCaptureCannotAttestOrdinaryIntGuardResult() throws Exception {
        Path entry = source("narrow.atto", """
                define actor Counter as
                  state { let int count = 0; }
                  susp receive(ActorMail<String> mail): void using state.write {
                    val i32 increment = 1;
                    val count = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + increment;
                      return s.count;
                    });
                    if count eq 1 do self.end(); fi
                    return;
                  }
                end
                """);
        assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }

    @Test
    void shadowedProcessCallCannotAttestBuiltinIntClock() throws Exception {
        Path entry = source("shadowed.atto", """
                define class Clock as
                  pub monotonic_ns(): i32 { return 1; }
                end
                pub fnc main(): void {
                  val process = new Clock();
                  val int started = process.monotonic_ns();
                  return;
                }
                """);
        assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }

    private static final String LITERAL_TRAVERSAL = """
            pub fnc main(): int {
              val powers = Array.of(-100, -10, -1);
              let int remaining = -123;
              for (const power of powers) {
                set remaining <- remaining - power;
              }
              return remaining;
            }
            """;

    @Test
    void firstReadonlyLiteralTraversalRetainsExactElementWidth() throws Exception {
        Path entry = source("literal-array.atto", LITERAL_TRAVERSAL);
        Path output = root.resolve("literal-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(-12L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
    }

    @Test
    void previouslyReferencedArrayCannotAttestLiteralElementWidth() throws Exception {
        Path entry = source("array-prior-use.atto", LITERAL_TRAVERSAL.replace("let int remaining",
                "powers.add(7); let int remaining"));
        var failure = assertThrows(RuntimeException.class,
                () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), failure::toString);
    }

    @Test
    void loopBodyCannotModifyOwnerAssumedToRetainLiteralWidth() throws Exception {
        Path entry = source("array-loop-use.atto", LITERAL_TRAVERSAL.replace("set remaining",
                "powers.add(7); set remaining"));
        var failure = assertThrows(RuntimeException.class,
                () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), failure::toString);
    }

}
