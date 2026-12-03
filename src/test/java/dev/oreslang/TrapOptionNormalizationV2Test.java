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
