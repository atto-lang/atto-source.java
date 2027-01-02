package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** A wait inside a task is a wait of the task. The function that starts the task goes on. */
@Timeout(60)
final class StartingATaskIsNotWaitingTest {
    private static final String CONFIG = """
            define class Config as
              pub let int n;
              constructor(int n) { self.n = n; }
            end
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, program, "start.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
        }
    }

    @Test void aFunctionWithALentObjectMayStartATask() {
        assertEquals(42, run(CONFIG + """
                fnc direct(int n): Future<int> { return task { await sleep(1); return n; }; }
                fnc nested(int n): Future<int> { return task { let Future<int> inner = task { await sleep(1); return n; }; return await inner; }; }
                fnc start(Config c): Future<int> { return direct(c.n); }
                fnc start_nested(Config c): Future<int> { return nested(c.n); }
                pub susp fnc main(): int { val c = new Config(21); return await start(c) + await start_nested(c); }
                """));
    }

    @Test void aFunctionThatWaitsAfterStartingATaskStillWaits() {
        String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(CONFIG + """
                susp fnc waits(int n): int { let Future<int> started = task { return n; }; return await started; }
                pub susp fnc main(): int {
                  let mut Config c = new Config(21);
                  val lent = borrow! c;
                  val int a = waits(1);
                  return lent.n + a;
                }
                """)).getMessage();
        assertTrue(message.contains("E_LOAN_SUSPEND"), message);
    }

    @Test void theResultOfACallIsCheckedOnce() {
        assertEquals(42, run("""
                fnc say(rebind Array<int> a): string { return "abc" + a.length.to_string(); }
                pub fnc main(): int {
                  val a = [1, 2];
                  val b = [1, 2, 3];
                  return if say(take! a).starts_with("abc") && say(take! b).ends_with("3") then 42 else 1 fi;
                }
                """));
    }
}
