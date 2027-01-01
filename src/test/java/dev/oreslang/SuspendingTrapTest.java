package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** `trap susp fnc` settles after every suspension and cleanup of its own body; `async` is the same modifier. */
@Timeout(60)
final class SuspendingTrapTest {
    private static final ByteArrayOutputStream OUTPUT = new ByteArrayOutputStream();

    private static String run(String program) throws Exception {
        OresCompiler.parseAndTypeCheck(program);
        OUTPUT.reset();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(OUTPUT).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "suspending-trap.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return OUTPUT.toString(StandardCharsets.UTF_8);
    }

    @ParameterizedTest @ValueSource(strings = {"susp", "async"})
    void aThrowBeforeOrAfterAWaitBecomesErrAfterCleanup(String marker) throws Exception {
        assertEquals("before,after,true:true|main", run("""
                MARK fnc ready(): int { rt cooperate; return 1; }
                trap MARK fnc before(): int { defer stdio.stdout.write("before,"); throw! new Error("a"); }
                trap MARK fnc after(): int { defer stdio.stdout.write("after,"); val n = ready(); throw! new Error("b"); }
                pub MARK fnc main(): void {
                  defer stdio.stdout.write("|main");
                  val Result<int, Error> a = before();
                  val Result<int, Error> b = after();
                  stdio.stdout.write(a.is_err()); stdio.stdout.write(":"); stdio.stdout.write(b.is_err());
                  return;
                }
                """.replace("MARK", marker)));
    }

    @ParameterizedTest @ValueSource(strings = {"susp", "async"})
    void theInnermostTrapSettlesAndTheOuterOneSeesAnOrdinaryValue(String marker) throws Exception {
        assertEquals("inner,outer,Ok:true", run("""
                MARK fnc ready(): int { rt cooperate; return 1; }
                trap MARK fnc inner(): int { defer stdio.stdout.write("inner,"); val n = ready(); throw! new Error("x"); }
                trap MARK fnc outer(): bool { defer stdio.stdout.write("outer,"); val r = inner(); return r.is_err(); }
                pub MARK fnc main(): void {
                  val Result<bool, Error> r = outer();
                  stdio.stdout.write("Ok:"); stdio.stdout.write(r.unwrap());
                  return;
                }
                """.replace("MARK", marker)));
    }

    @Test void theErrKeepsTheThrownError() throws Exception {
        assertEquals("exact message", run("""
                trap susp fnc fails(): int { rt cooperate; throw! new Error("exact message"); }
                pub susp fnc main(): void {
                  match fails() over
                    on Err(e) -> { stdio.stdout.write(e.message); }
                    on Ok(v) -> { stdio.stdout.write("unexpected"); }
                  end
                  return;
                }
                """));
    }

    @Test void aRaiseEscapesTheTrap() {
        PolyglotException failure = assertThrows(PolyglotException.class, () -> run("""
                trap susp fnc fails(): int { rt cooperate; raise! new Error("raised"); }
                pub susp fnc main(): void { val r = fails(); stdio.stdout.write("unreachable"); return; }
                """));
        assertTrue(failure.getMessage().contains("raised"), failure::getMessage);
        assertEquals("", OUTPUT.toString(StandardCharsets.UTF_8));
    }

    @Test void theCallersOwnFailureIsNotSettledByTheCalleesTrap() {
        PolyglotException failure = assertThrows(PolyglotException.class, () -> run("""
                trap susp fnc index(): int { rt cooperate; return 9; }
                pub susp fnc main(): void {
                  val a = [1];
                  stdio.println(a[index().unwrap()]);
                  return;
                }
                """));
        assertTrue(failure.getMessage().contains("index 9 outside length 1"), failure::getMessage);
    }

    @Test void aPanicEscapesTheTrapAfterCleanup() {
        PolyglotException failure = assertThrows(PolyglotException.class, () -> run("""
                susp fnc ready(): int { rt cooperate; return 1; }
                trap susp fnc fails(): int { defer stdio.stdout.write("cleanup"); val n = ready(); panic! new Error("stop here"); }
                pub susp fnc main(): void { val r = fails(); stdio.stdout.write("unreachable"); return; }
                """));
        assertTrue(failure.getMessage().contains("stop here"), failure::getMessage);
        assertEquals("cleanup", OUTPUT.toString(StandardCharsets.UTF_8));
    }

    @Test void aCancelledTaskIsNotSettledAsErr() throws Exception {
        assertEquals("cleanup,cancelled", run("""
                trap susp fnc spin(): int { defer stdio.stdout.write("cleanup,"); loop { rt cooperate; } return 1; }
                pub susp fnc main(): void {
                  let Future<void> job = task { val r = spin(); stdio.stdout.write("settled"); return; };
                  let mut int i = 0;
                  while i < 20 { rt cooperate; i = i + 1; }
                  job.cancel();
                  stdio.stdout.write(await job.get_done());
                  return;
                }
                """).replace("#cancelled", "cancelled"));
    }

    @ParameterizedTest @ValueSource(strings = {"susp gen*", "async gen*", "async generator", "susp generator"})
    void everySuspendingGeneratorSpellingIsOneProtocol(String head) throws Exception {
        String kind = head.endsWith("generator") ? head + " fnc" : head;
        assertEquals("Ok([1, 1, 2, 2])", run("""
                %s twice(int x): AsyncIterator<int> { yield x; yield x; }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1;
                  writech ch, 2;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).flat_map(twice).collect(10));
                }
                """.formatted(kind)));
    }
}
