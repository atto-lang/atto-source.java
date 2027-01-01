package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Actual guest differential: nested call cleanup and catch/trap outcome, not a copied evaluator. */
@Timeout(120)
final class NestedExceptionRouteGuestTest {
    private static final int[] DEPTHS = {1, 2, 4, 8};

    private static String layers(int depth, int catchAt, boolean panic) {
        StringBuilder p = new StringBuilder("""
                define class Animal as
                end
                define class Dog extends Animal as
                end
                define class Cat extends Animal as
                end
                fnc layer0(Animal animal): void {
                  defer stdio.stdout.write("D0|");
                """);
        p.append(panic ? """
                  val Option<int> absent = None;
                  val int value = absent.expect("nested route panic");
                """ : """
                  val Animal other = new Cat();
                  val Dog dog = other as Dog;
                """);
        p.append("  stdio.stdout.write(\"unreachable|\"); return;\n}\n");
        for (int i = 1; i <= depth; i++) {
            p.append("fnc layer").append(i).append("(Animal animal): void {\n")
                    .append("  defer stdio.stdout.write(\"D").append(i).append("|\");\n");
            if (i == catchAt) {
                p.append("  try { layer").append(i - 1).append("(animal); } catch (err) {\n")
                        .append("    stdio.stdout.write(\"C").append(i).append("|\");\n")
                        .append("  } finally { stdio.stdout.write(\"F").append(i).append("|\"); }\n");
            } else {
                p.append("  layer").append(i - 1).append("(animal);\n");
            }
            p.append("  stdio.stdout.write(\"R").append(i).append("|\"); return;\n}\n");
        }
        return p.toString();
    }

    private static String guard(int depth) {
        return "trap fnc guarded(Animal animal): int { layer" + depth + "(animal); return 1; }\n";
    }

    private static String cleanup(int first, int last) {
        StringBuilder expected = new StringBuilder();
        for (int i = first; i <= last; i++) expected.append("D").append(i).append("|");
        return expected.toString();
    }

    @Test
    void nearestOrdinaryCatchResumesOnlyItsOwnAndOuterFrames() throws Exception {
        for (int depth : DEPTHS) {
            int middle = Math.max(1, depth / 2);
            String program = layers(depth, middle, false) + guard(depth) + """
                    pub fnc main(): void {
                      val Result<int, Error> result = guarded(new Cat());
                      stdio.stdout.write(result.is_ok());
                      return;
                    }
                    """;
            StringBuilder expected = new StringBuilder(cleanup(0, middle - 1))
                    .append("C").append(middle).append("|F").append(middle).append("|");
            for (int i = middle; i <= depth; i++)
                expected.append("R").append(i).append("|D").append(i).append("|");
            expected.append("true");
            assertEquals(expected.toString(), run(program), "depth " + depth);
        }
    }

    @Test
    void ordinaryFailureWithoutInnerCatchBecomesErrAfterAllDefers() throws Exception {
        for (int depth : DEPTHS) {
            String program = layers(depth, -1, false) + guard(depth) + """
                    pub fnc main(): void {
                      val Result<int, Error> result = guarded(new Cat());
                      stdio.stdout.write(result.is_err());
                      return;
                    }
                    """;
            assertEquals(cleanup(0, depth) + "true", run(program), "depth " + depth);
        }
    }

    @Test
    void panicBypassesInnerCatchAndOuterTrapButExecutesCleanup() throws Exception {
        for (int depth : DEPTHS) {
            int middle = Math.max(1, depth / 2);
            String program = layers(depth, middle, true) + guard(depth) + """
                    pub fnc main(): void {
                      defer stdio.stdout.write("M");
                      val Result<int, Error> result = guarded(new Cat());
                      stdio.stdout.write("unreachable|");
                      return;
                    }
                    """;
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program), "depth " + depth);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            var thrown = assertThrows(PolyglotException.class, () -> eval(program, output), "depth " + depth);
            assertTrue(thrown.getMessage().contains("nested route panic"), thrown::getMessage);
            String expected = cleanup(0, middle - 1) + "F" + middle + "|" + cleanup(middle, depth) + "M";
            assertEquals(expected, output.toString(StandardCharsets.UTF_8), "depth " + depth);
        }
    }

    @Test
    void strictProfileExplicitlyRejectsTheUnqualifiedNestedTrapContract() {
        // Strict admission is explicit, not inferred from an .atto filename.
        // These are negative controls until checked Error/throw/trap lowering lands.
        // Do not weaken the gate to make compatibility-mode traces pass.
        for (int depth : DEPTHS) {
            int middle = Math.max(1, depth / 2);
            for (String layers : new String[]{
                    layers(depth, middle, false),
                    layers(depth, -1, false),
                    layers(depth, middle, true)}) {
                String program = layers + guard(depth) + """
                        pub fnc main(): void {
                          val Result<int, Error> result = guarded(new Cat());
                          return;
                        }
                        """;
                var parserFailure = assertThrows(IllegalArgumentException.class,
                        () -> dev.oreslang.parser.Parser.parseStrictAtto(program), "depth " + depth);
                assertTrue(parserFailure.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"),
                        parserFailure::getMessage);
                var compilerFailure = assertThrows(IllegalArgumentException.class,
                        () -> OresCompiler.parseAndTypeCheckStrictAtto(program), "depth " + depth);
                assertTrue(compilerFailure.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"),
                        compilerFailure::getMessage);
            }
        }
    }

    @Test
    void explicitlyRethrownTypedUnwrapErrorSettlesAsyncTrapAfterCleanup() throws Exception {
        String program = """
                async fnc ready(): int { rt cooperate; return 1; }
                async trap fnc reroute(bool pause): int {
                  defer stdio.stdout.write("D|");
                  if pause then
                    val n = await ready();
                  fi
                  try {
                    val Option<int> missing = None;
                    return missing.unwrap();
                  } catch (err) {
                    val Error typed = err as Error;
                    stdio.stdout.write("C|");
                    throw typed;
                  }
                }
                pub async fnc main(): void {
                  val Result<int, Error> first = await reroute(false);
                  stdio.stdout.write(first.is_err());
                  stdio.stdout.write("|");
                  val Result<int, Error> second = await reroute(true);
                  stdio.stdout.write(second.is_err());
                  return;
                }
                """;
        assertEquals("C|D|true|C|D|true", run(program));
    }

    private static String run(String program) throws Exception {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        eval(program, output);
        return output.toString(StandardCharsets.UTF_8);
    }

    private static void eval(String program, ByteArrayOutputStream output) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "nested-exception-route.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
    }
}
