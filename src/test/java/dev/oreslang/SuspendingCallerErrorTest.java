package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A failure in the caller right after a {@code susp fnc} call keeps its own message. */
final class SuspendingCallerErrorTest {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private void run(String source) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false").out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "caller-error.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
    }

    private String failure(String source) {
        String message = assertThrows(PolyglotException.class, () -> run(source)).getMessage();
        assertFalse(message.contains("delivered twice"), message);
        return message;
    }

    private static String indexed(String effect, String body) {
        return effect + "fnc index(): int { " + body + "return 9; }\n"
                + "pub susp fnc main(): void { val a = [1]; stdio.println(a[index()]); return; }";
    }

    @Test void theMessageMatchesAnOrdinaryCall() {
        String ordinary = failure(indexed("", ""));
        assertTrue(ordinary.contains("9"), ordinary);
        assertEquals(ordinary, failure(indexed("susp ", "")));
        assertEquals(ordinary, failure(indexed("susp ", "await 1; ")));
    }

    @Test void nestedSuspendingCallsKeepIt() {
        assertEquals(failure(indexed("", "")), failure("""
                susp fnc inner(): int { return await 9; }
                susp fnc index(): int { return inner(); }
                pub susp fnc main(): void { val a = [1]; stdio.println(a[index()]); return; }
                """));
    }

    @Test void theCalleeCleansUpOnceAndTheCallerCanCatch() throws Exception {
        run("""
                susp fnc index(): int { defer || -> { stdio.println("cleanup"); }; return await 9; }
                pub susp fnc main(): void {
                  val a = [1];
                  try { stdio.println(a.get(index())); } catch (Error e) { stdio.println("caught"); }
                  return;
                }
                """);
        assertEquals("cleanup\ncaught", out.toString(StandardCharsets.UTF_8).trim());
    }

    /** {@code a[i]} outside the array is a panic, which no catch handles (atto-spec chapter 17). */
    @Test void aBadElementIndexInTheCallerIsNotCaught() {
        failure("""
                susp fnc index(): int { defer || -> { stdio.println("cleanup"); }; return await 9; }
                pub susp fnc main(): void {
                  val a = [1];
                  try { stdio.println(a[index()]); } catch (Error e) { stdio.println("caught"); }
                  return;
                }
                """);
        assertEquals("cleanup", out.toString(StandardCharsets.UTF_8).trim());
    }

    @Test void theCalleeCleansUpOnceWhenNothingCatches() {
        failure("""
                susp fnc index(): int { defer || -> { stdio.println("cleanup"); }; return await 9; }
                pub susp fnc main(): void { val a = [1]; stdio.println(a[index()]); return; }
                """);
        assertEquals("cleanup", out.toString(StandardCharsets.UTF_8).trim());
    }

    @Test void aFailureInsideTheCalleeIsUnchanged() {
        assertTrue(failure("""
                susp fnc bad(): int { await 1; throw new Error("callee failed"); }
                pub susp fnc main(): void { stdio.println(bad()); return; }
                """).contains("callee failed"));
    }
}
