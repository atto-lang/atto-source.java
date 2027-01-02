package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class AsyncTrapResultCandidateTest {
    private static String run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "async-trap-result.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void suspendingTrapYieldsOneResultForImmediateAwaitedOptionAndExistingResult() throws Exception {
        String source = """
                susp fnc ready(): int { rt cooperate; return 42; }
                susp trap! fnc immediate(): int { return 42; }
                trap async fnc later(): int { return ready(); }
                async trap fnc maybe(bool present): Option<int> {
                  val int n = ready();
                  if present then return Some(n); fi
                  return None;
                }
                async trap fnc existing(): Result<int, Error> {
                  return Ok(ready());
                }
                async trap fnc unit(): void { val int n = ready(); return; }
                pub susp fnc main(): void {
                  val Result<int, Error> a = immediate();
                  val Future<Result<int, Error>> later_future = task { return later(); };
                  val Result<int, Error> b = await later_future;
                  val Result<Option<int>, Error> c = maybe(true);
                  val Result<Option<int>, Error> d = maybe(false);
                  val Result<int, Error> e = existing();
                  val Result<void, Error> f = unit();
                  stdio.stdout.write(a.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(b.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(c.unwrap().unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(d.unwrap().is_none());
                  stdio.stdout.write(":");
                  stdio.stdout.write(e.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(f.is_ok());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("42:42:42:true:42:true", run(source));
    }

    @Test
    void qualifiedAsyncTrapPreservesTextErrorAndWidensOnlyErrorArm() throws Exception {
        String source = """
                define module safely as
                  pub async fnc ready(): int { rt cooperate; return 42; }
                  pub async trap fnc reject_text(): Result<int, String> {
                    val int n = ready();
                    return Err("original result error");
                  }
                  pub async trap fnc accept(): Result<int, String> {
                    return Ok(ready());
                  }
                end
                pub susp fnc main(): void {
                  val Future<Result<int, String | Error>> failed = task { return safely.reject_text(); };
                  val Result<int, String | Error> bad = await failed;
                  val Result<int, String | Error> good = safely.accept();
                  stdio.stdout.write(bad.is_err());
                  stdio.stdout.write(":");
                  match bad over
                    on Err(failure) -> { stdio.stdout.write(failure); }
                    on Ok(value) -> { stdio.stdout.write("unexpected"); }
                  end
                  stdio.stdout.write(":");
                  stdio.stdout.write(good.unwrap());
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("true:original result error:42", run(source));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source.replace(
                        "Future<Result<int, String | Error>>",
                        "Future<Result<Result<int, String>, Error>>")));
    }

    @Test
    void aSuspendingTrapCallIsAResultAndNothingElse() {
        String source = """
                async trap fnc later(): int { return 42; }
                pub susp fnc main(): void {
                  val Result<int, Error> f = later();
                  return;
                }
                """;
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)));
        for (String wrong : new String[]{"int", "Option<int>", "Future<Result<int, Error>>", "Result<Future<int>, Error>"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> TypeChecker.check(Parser.parse(
                            source.replace("Result<int, Error>", wrong))));
        }
    }

    @Test
    void panicAfterAwaitDoesNotBecomeErr() {
        String source = """
                async fnc ready(): int { rt cooperate; return 42; }
                async trap fnc later(): int {
                  val int n = ready();
                  val Option<int> absent = None;
                  return absent.expect("async-candidate-panic-sentinel");
                }
                pub susp fnc main(): void {
                  val Result<int, Error> r = later();
                  stdio.stdout.write("unreachable");
                  return;
                }
                """;
        PolyglotException failure = assertThrows(PolyglotException.class, () -> run(source));
        assertTrue(failure.getMessage().contains("async-candidate-panic-sentinel"), failure::getMessage);
    }

    @Test
    void strictSourceGateRemainsUntilTypedGuestThrowLowering() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto("""
                async trap! fnc later(): int { return 42; }
                pub fnc main(): int { return 0; }
                """));
    }
}
