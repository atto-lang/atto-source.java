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

/** `catch (e)` binds the original Error, and `throw! e` passes that same object on. */
@Timeout(60)
final class RethrowCaughtErrorTest {
    private static final ByteArrayOutputStream OUTPUT = new ByteArrayOutputStream();

    private static String run(String program) throws Exception {
        OresCompiler.parseAndTypeCheck(program);
        OUTPUT.reset();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(OUTPUT).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "rethrow.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return OUTPUT.toString(StandardCharsets.UTF_8);
    }

    private static String refusal(String program) {
        return assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(program)).getMessage();
    }

    @ParameterizedTest @ValueSource(strings = {"e", "Error e"})
    void theClassAndMessageSurviveTwoRethrowsAndEachFinallyRunsOnce(String binder) throws Exception {
        assertEquals("one,two,http|gone", run("""
                define class HttpError extends Error as
                end
                fnc first(): int { throw! new HttpError("gone"); }
                fnc second(): int { try { return first(); } catch (BINDER) { throw! e; } finally { stdio.stdout.write("one,"); } }
                fnc third(): int { try { return second(); } catch (BINDER) { throw! e; } finally { stdio.stdout.write("two,"); } }
                pub fnc main(): int {
                  try { return third(); }
                  catch (BINDER) {
                    if e is type HttpError; do stdio.stdout.write("http|"); fi
                    stdio.stdout.write(e.message);
                  }
                  return 0;
                }
                """.replace("BINDER", binder)));
    }

    @Test void aRuntimeFailureKeepsItsKindAndMessage() throws Exception {
        assertEquals("channel is closed|channel is closed|div|ORES_I64_DIVISION_BY_ZERO", run("""
                susp fnc pull(Channel<int> ch): int {
                  try { return readch ch; } catch (e) { stdio.stdout.write(e.message + "|"); throw! e; }
                }
                fnc div(int d): int { try { return Integer.div_trunc(1, d); } catch (e) { throw! e; } }
                pub susp fnc main(): int {
                  val Channel<int> ch = Channel.new<int>(1);
                  ch.close();
                  try { val n = await pull(ch); } catch (e) { stdio.stdout.write(e.message + "|"); }
                  try { return div(0); }
                  catch (e) {
                    if e is type DivisionByZeroError; do stdio.stdout.write("div|"); fi
                    stdio.stdout.write(e.message);
                  }
                  return 0;
                }
                """));
    }

    @Test void itCrossesAwaitsTasksAndTrap() throws Exception {
        assertEquals("await,task,trap", run("""
                susp fnc late(String why): int { rt cooperate; throw! new Error(why); }
                susp fnc passed(String why): int { try { return await late(why); } catch (e) { throw! e; } }
                fnc now(): int { throw! new Error("trap"); }
                fnc trapped(): int {
                  match trap! now() over
                    on Ok(v) -> { return v; }
                    on Err(e) -> { throw! e; }
                  end
                }
                pub susp fnc main(): int {
                  try { val a = await passed("await"); } catch (e) { stdio.stdout.write(e.message + ","); }
                  val Future<int> t = task { return await passed("task"); };
                  try { val b = await t; } catch (e) { stdio.stdout.write(e.message + ","); }
                  try { val c = trapped(); } catch (e) { stdio.stdout.write(e.message); }
                  return 0;
                }
                """));
    }

    @Test void raiseTakesACaughtErrorPastTheNextCatch() {
        PolyglotException failure = assertThrows(PolyglotException.class, () -> run("""
                fnc inner(): int { throw! new Error("one"); }
                fnc outer(): int { try { return inner(); } catch (e) { raise! e; } }
                pub fnc main(): int { try { return outer(); } catch (e) { return 7; } }
                """));
        assertTrue(failure.getMessage().contains("one"), failure.getMessage());
    }

    @Test void aCaughtErrorHasOneOwnerAndOnlyAnErrorCanBeThrown() {
        String moved = refusal("""
                fnc sink(rebind Error e): void { return; }
                pub fnc main(): int { try { return 1; } catch (e) { sink(take! e); throw! e; } }
                """);
        assertTrue(moved.contains("E_MOVED"), moved);
        String text = refusal("pub fnc main(): int { try { return 1; } catch (e) { throw! e.message; } }");
        assertTrue(text.contains("throw requires an Error value"), text);
    }
}
