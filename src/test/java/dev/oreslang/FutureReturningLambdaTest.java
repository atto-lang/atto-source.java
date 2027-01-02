package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** A lambda typed {@code fnc(...) => Future<T>} returns the Future itself, as a named function does. */
final class FutureReturningLambdaTest {
    private static final String LIBRARY = """
            fnc inc(int x): Future<int> { const Future<int> r = task { return x + 1; }; return r; }
            fnc twice(rebind (fnc(int) => Future<int>) f, int x): Future<int> {
              return f(x).flat_map(|int a| -> f(a));
            }
            fnc generic<T>(rebind (fnc(T) => Future<T>) f, T x): Future<T> {
              return f(x).flat_map(|T a| -> f(a));
            }
            fnc held(rebind (fnc(int) => Future<int>) f, int x): Future<int> {
              const Future<int> a = f(x);
              return a.flat_map(|int b| -> f(b));
            }
            fnc plain(int x): int { return x + 1; }
            fnc sync_twice((fnc(int) => int) f, int x): int { return f(f(x)); }
            """;

    private static int run(String body) throws Exception {
        try (Context context = Context.newBuilder("ores").out(new ByteArrayOutputStream())
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores",
                    LIBRARY + "pub susp fnc main(): int { " + body + " }", "lambda.atto").build()).asInt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return await twice(inc, 40);",
            "return await twice(|int x| -> inc(x), 40);",
            "return await twice(|int x| : Future<int> -> inc(x), 40);",
            "return await twice(|int x| -> { return inc(x); }, 40);",
            "return await held(|int x| -> inc(x), 40);",
            "return await generic<int>(|int x| -> inc(x), 40);",
            "const int k = 1; return await twice(|int x| -> inc(x + k), 38);",
            "const (fnc(int) => Future<int>) f = |int x| -> inc(x); return await twice(take! f, 40);",
            "const (fnc(int) => Future<int>) f = |int x| -> inc(x); return await f(40).flat_map(|int a| -> f(a));",
            "const (fnc(int) => Future<int>) f = |int x| -> inc(x); const int v = await f(41); return v;",
            "return sync_twice(|int x| -> plain(x), 40);",
    })
    void callersReceiveTheFuture(String body) throws Exception {
        assertEquals(42, run(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return await twice(|int x| -> { const Future<int> r = task { panic new Error(\"boom\"); return x; }; return r; }, 1);",
    })
    void failuresStillReachTheAwaitingCaller(String body) {
        var failure = assertThrows(PolyglotException.class, () -> run(body));
        assertTrue(failure.getMessage().contains("boom"), failure.getMessage());
    }
}
