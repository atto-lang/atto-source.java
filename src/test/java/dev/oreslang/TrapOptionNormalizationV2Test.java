package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class TrapOptionNormalizationV2Test {
    private static final String DECLS = """
            fnc optional(bool present): Option<int> {
              stdio.stdout.write("E");
              if present then return Some(42); fi
              return None;
            }
            """;
    @Test void dynamicSomeAndNoneRunExactlyOnce() throws Exception {
        String source = DECLS + """
                pub fnc main(): void {
                  val Result<int, Error> a = trap! optional(true);
                  val Result<int, Error> b = trap optional(false);
                  stdio.stdout.write(a.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(b.is_err());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("EE42:true", run(source));
    }

    @Test void nestedOptionAndExistingResultAreNotRecursivelyFlattened() throws Exception {
        String source = """
                fnc nested(): Option<Option<int>> {
                  val Option<int> missing = None;
                  return Some(missing);
                }
                fnc existing(): Result<Option<int>, Error> {
                  val Option<int> missing = None;
                  return Ok(missing);
                }
                pub fnc main(): void {
                  val Result<Option<int>, Error> a = trap! nested();
                  val Result<Option<int>, Error> b = trap! existing();
                  stdio.stdout.write(a.unwrap().is_none());
                  stdio.stdout.write(":");
                  stdio.stdout.write(b.unwrap().is_none());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("true:true", run(source));
    }

    @Test void expectedTypeCannotSelectHistoricalPreservation() {
        String source = DECLS + """
                pub fnc main(): void {
                  val Result<Option<int>, Error> wrong = trap! optional(false);
                  return;
                }
                """;
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test void noneConversionDoesNotInvokeCatchOrRepeatCleanup() throws Exception {
        String source = """
                fnc absent(): Option<int> {
                  defer stdio.stdout.write("D");
                  return None;
                }
                pub fnc main(): void {
                  try {
                    val Result<int, Error> a = trap! absent();
                    stdio.stdout.write(a.is_err());
                  } catch (err) {
                    stdio.stdout.write("UNEXPECTED_CATCH");
                  }
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("Dtrue", run(source));
    }

    @Test void declarationAndFunctionValueShareTheNormalizedSignature() throws Exception {
        String source = """
                trap fnc optional(bool present): Option<int> {
                  stdio.stdout.write("E");
                  if present then return Some(42); fi
                  return None;
                }
                pub fnc main(): void {
                  val Fnc<bool, Result<int, Error>> callback = optional;
                  val Result<int, Error> a = optional(true);
                  val Result<int, Error> b = callback(false);
                  stdio.stdout.write(a.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(b.is_err());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("EE42:true", run(source));
    }

    @Test void declarationReturningExistingResultPreservesNestedOption() throws Exception {
        String source = """
                trap fnc nested(): Result<Option<int>, Error> {
                  val Option<int> missing = None;
                  return Ok(missing);
                }
                pub fnc main(): void {
                  val Result<Option<int>, Error> r = nested();
                  stdio.stdout.write(r.unwrap().is_none());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("true", run(source));
    }

    @Test void scalarLocalStatusQueriesUseCheckedProjectionPlans() throws Exception {
        String source = """
                pub fnc main(): int {
                    val Option<int> present_value = Some(42);
                    val Option<int> absent_value = None;
                    val bool some_ok = (trap! present_value).is_ok();
                    val bool some_err = (trap present_value).is_err();
                    val bool none_ok = (trap! absent_value).is_ok();
                    val bool none_err = (trap absent_value).is_err();
                    stdio.stdout.write(some_ok);
                    stdio.stdout.write(some_err);
                    stdio.stdout.write(none_ok);
                    stdio.stdout.write(none_err);
                    return some_ok ? (some_err ? 1 : (none_ok ? 2 : (none_err ? 42 : 3))) : 4;
                }
                """;
        var program = OresCompiler.parseAndTypeCheck(source);
        var plans = dev.oreslang.ast.CheckedTrapPlansV2.forProgram(program);
        assertEquals(4L, plans.values().stream()
                .filter(dev.oreslang.ast.CheckedTrapPlansV2::isStatus).count());
        assertEquals("truefalsefalsetrue", run(source));
    }

    @Test void canonicalStatusQueryFixtureReturns42WithoutOutput() throws Exception {
        String source;
        try (var input = getClass().getResourceAsStream("/trap-v2/status-query.atto")) {
            assertNotNull(input, "missing canonical status-query resource");
            source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var program = OresCompiler.parseAndTypeCheck(source);
        assertEquals(4L, dev.oreslang.ast.CheckedTrapPlansV2.forProgram(program)
                .values().stream().filter(dev.oreslang.ast.CheckedTrapPlansV2::isStatus).count());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, source, "status-query.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            assertEquals(42L, context.eval(guest).asLong());
        }
        assertEquals("", output.toString(StandardCharsets.UTF_8));
    }

    @Test void effectfulOperandRemainsUnfusedAndExecutesOnce() throws Exception {
        String source = DECLS + """
                pub fnc main(): void {
                    stdio.stdout.write((trap! optional(true)).is_ok());
                    stdio.stdout.write((trap! optional(false)).is_err());
                    return;
                }
                """;
        var program = OresCompiler.parseAndTypeCheck(source);
        assertTrue(dev.oreslang.ast.CheckedTrapPlansV2.forProgram(program).values().stream()
                .noneMatch(dev.oreslang.ast.CheckedTrapPlansV2::isStatus));
        assertEquals("EtrueEtrue", run(source));
    }

    private static String run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "trap-v2.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
