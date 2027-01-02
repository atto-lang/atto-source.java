package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Generic parameters are inferred from callbacks wherever they appear in the call. */
final class CallbackGenericInferenceTest {
    private static final String LIBRARY = """
            fnc inc(int x): int { return x + 1; }
            fnc name(int x): string { return x == 42 ? "answer" : "other"; }
            fnc later(int x): Future<int> { const Future<int> r = task { return x + 1; }; return r; }
            fnc later_name(int x): Future<string> {
              const Future<string> r = task { return x == 42 ? "answer" : "other"; };
              return r;
            }
            define module ops as
              pub fnc label(int x): string { return x == 42 ? "answer" : "other"; }
            end
            fnc first<A, B>((fnc(A) => B) f, A x): B { return f(x); }
            fnc last<A, B>(A x, (fnc(A) => B) f): B { return f(x); }
            fnc same<T>((fnc(T) => T) f, T x): T { return f(x); }
            fnc pipe<A, B, C>((fnc(A) => B) f, (fnc(B) => C) g, A x): C { return g(f(x)); }
            fnc chain<A, B, C>((fnc(A) => Future<B>) f, rebind (fnc(B) => Future<C>) g, A x): Future<C> {
              return f(x).flat_map(|B b| -> g(b));
            }
            """;

    private static String run(String body) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").out(out).err(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            context.eval(Source.newBuilder("ores",
                    LIBRARY + "pub susp fnc main(): int { " + body + " return 0; }", "infer.atto").build());
        }
        return out.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "print(first(name, 42));",
            "print(last(42, name));",
            "print(first(ops.label, 42));",
            "print(pipe(inc, name, 41));",
            "print(await chain(later, later_name, 41));",
            "print(first(|int x| : string -> \"answer\", 1));",
            "print(first(|int x| -> \"answer\", 1));",
            "print(first(|x| -> name(x), 42));",
            "print(last(42, |x| -> name(x)));",
            "print(pipe(|x| -> x + 1, |y| -> name(y), 41));",
            "const string s = pipe(inc, name, 41); print(s);",
            "print(pipe<int, int, string>(inc, name, 41));",
    })
    void resultTypesFlowThroughCallbacks(String body) throws Exception {
        assertEquals("answer", run(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "print(same(|x| -> x + 1, 41));",
            "print(same(|int x| -> x + 1, 41));",
            "print(same(inc, 41));",
            "const int k = 2; print(first(|x| -> x + k, 40));",
    })
    void lambdaPositionDoesNotMatter(String body) throws Exception {
        assertEquals("42", run(body));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "initializer for n has type STRING but expected INT # const int n = pipe(inc, name, 41); print(n);",
            "conflicting inference for generic 'B' # print(pipe(name, inc, 41));",
            "conflicting inference for generic 'T' # print(same(name, 41));",
            "lambda parameter x has type INT but expected STRING # print(first(|string x| -> x, 41));",
            "cannot infer generic parameter(s) [B] # print(first(|x| -> { const int y = x; return y; }, 41));",
    })
    void mismatchesAndUnreadableResultsAreRejectedBeforeGuestCode(String expected, String body) {
        var failure = assertThrows(PolyglotException.class, () -> run("print(\"ran\"); " + body));
        assertTrue(failure.getMessage().contains(expected), failure.getMessage());
        assertFalse(failure.getMessage().contains("CompletionException"), "guest code ran: " + failure.getMessage());
    }
}
