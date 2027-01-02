package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A lambda copies a variable that it only reads, and takes one that it sets
 * (atto-spec decisions/2027-01-01-objects-in-lambdas.md, rules 2 and 3).
 */
@Timeout(60)
final class LambdaVariablesTest {
    private static String main(String body) {
        return "pub susp fnc main(): int {\n" + body + "\n}\n";
    }

    private static long run(String body) {
        String program = main(body);
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, program, "variables.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
        }
    }

    private static void refused(String code, String reason, String body) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(main(body))).getMessage();
        assertTrue(message.contains(code) && message.contains(reason), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "|int x| -> x + n",
            "|int x| -> { return x + n; }",
            "|int x| -> { val h = || -> n; return x + h(); }"})
    void aLambdaKeepsTheValueFromWhenItWasMade(String lambda) {
        assertEquals(1, run("let int n = 1; val g = LAMBDA; set n <- 5; return g(0);".replace("LAMBDA", lambda)));
    }

    @Test
    void soDoesALambdaThatWaits() {
        assertEquals(1, run("""
                let int n = 1;
                val g = susp |int x| : int -> { await process.sleep_async(1); return x + n; };
                set n <- 5;
                return await g(0);
                """));
    }

    @Test
    void eachLambdaFromALoopKeepsItsOwnValue() {
        assertEquals(12, run("""
                let int n = 1;
                val all = new Array<fnc() => int>();
                for (let int i = 0; i < 2; i++) { all.add(|| -> n); set n <- n + 10; }
                return all[0]() + all[1]();
                """));
    }

    @Test
    void aLambdaInsideCopiesWhatTheOneAroundItCounts() {
        assertEquals(42, run("""
                let int n = 0;
                val f = || : int -> {
                  set n <- n + 1;
                  val g = |int x| -> x * 10 + n;
                  set n <- n + 1;
                  return g(1);
                };
                return f() + f() + f() + 3;
                """));
    }

    @Test
    void aDeferReadsTheLastValue() {
        assertEquals(7, run("""
                let int seen = 0;
                if true do
                  let int n = 1;
                  defer || -> { set seen <- n; };
                  set n <- 7;
                fi
                return seen + 0;
                """));
    }

    @Test
    void aLambdaThatSetsAVariableIsMadeOnlyOnce() {
        refused("E_MOVED", "'n' from a repeating loop", """
                let int n = 1;
                let int sum = 0;
                for (let int i = 0; i < 2; i++) {
                  val f = || : int -> { set n <- n + 1; return n; };
                  set sum <- sum + f();
                }
                return sum;
                """);
    }

    @Test
    void aLambdaInsideCannotSetWhatTheOneAroundItKeeps() {
        refused("E_BORROW", "a lambda inside cannot set 'n'", """
                let int n = 1;
                val f = || : int -> { val g = || : int -> { set n <- n + 1; return n; }; return g(); };
                return f();
                """);
    }
}
