package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A callback that ends by calling a plain function yields that function's value.
 * Functions that loop run as source tasks; the task's Future must not leak out.
 * {@code sleep} is the opposite case: it declares a Future, so callers keep it.
 */
final class CallbackResultTest {
    private static final String LIBRARY = """
            pub define class Box as
              pub let int item;
              pub constructor(int item) { self.item = item; }
            end
            fnc sum(int n): int {
              let mut int total = 0;
              for (let mut int i = 1; i <= n; i = i + 1) { total = total + i; }
              return total;
            }
            fnc boxed(int n): Box { return new Box(sum(n)); }
            fnc later(int n): Future<int> { const int k = sum(n); return task { return k; }; }
            fnc fails(int n): int { if (sum(n) > 0) then panic new Error("boom"); fi return n; }
            fnc count(int n, int acc): int { if (n == 0) then return acc; fi return count(n - 1, acc + 1); }
            fnc pause(): Future<void> { return sleep(1); }
            fnc eight(): Future<int> { return task { return 8; }; }
            """;

    private static int run(String body) throws Exception {
        try (Context context = Context.newBuilder("ores").out(new ByteArrayOutputStream())
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores",
                    LIBRARY + "pub susp fnc main(): int { " + body + " }", "callback.atto").build()).asInt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return await eight().map(|int x| -> sum(x)) + 6;",
            "return await eight().map(|int x| : int -> { return sum(x); }) + 6;",
            "return await eight().map(sum) + 6;",
            "const Box b = await eight().map(|int x| -> boxed(x)); return b.item + 6;",
            "return await eight().map(|int x| -> sum(x)).map(|int y| -> sum(y)) - 624;",
            "return await eight().flat_map(|int x| -> later(x)) + 6;",
            "let Option<int> o = Some(8); const r = o.map(|int x| -> sum(x)); return r.unwrap() + 6;",
            "return await eight().map(|int x| -> count(50000, x)) - 49966;",
    })
    void aCallbackDeliversTheValueOfItsLastCall(String body) throws Exception {
        assertEquals(42, run(body));
    }

    @Test
    void aFutureTheCallbackReturnsStaysAValue() throws Exception {
        assertEquals(42, run("const Future<int> n = await eight().map(|int x| : Future<int> -> later(x)); return await n + 6;"));
    }

    @Test
    void aFailureInTheLastCallFailsTheMappedFuture() {
        PolyglotException failure = assertThrows(PolyglotException.class,
                () -> run("return await eight().map(|int x| -> fails(x));"));
        assertTrue(failure.getMessage().contains("boom"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return await sleep(1).map(|void x| : int -> 42);",
            "return await sleep(1).flat_map(|void x| : Future<int> -> task { return 42; });",
            "return await pause().map(|void x| : int -> 42);",
            "const r = await Future.all_settled([sleep(1), sleep(2)]); return r.length + 40;",
            "await Future.all([sleep(1), sleep(2)]); return 42;",
            "await Future.any([sleep(1), sleep(2)]); return 42;",
            "await Future.race([sleep(1), sleep(2)]); return 42;",
            "const Future<void> f = sleep(1); await f; await sleep(1); return 42;",
    })
    void sleepIsAnOrdinaryFuture(String body) throws Exception {
        assertEquals(42, run(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {"await sleep(40);", "sleep(40);", "if (true) then sleep(40); fi"})
    void sleepAsAStatementWaits(String statement) throws Exception {
        assertEquals(1, run("const int start = process.monotonic_ns(); " + statement
                + " return process.monotonic_ns() - start >= 40000000 ? 1 : 0;"));
    }

    @Test
    void onSuccessWaitsForItsCallbackAndKeepsTheValue() throws Exception {
        assertEquals(42, run("val Channel<int> seen = Channel.new<int>(1); "
                + "const int v = await eight().on_success(|int x| -> { writech seen, sum(x); return; }); "
                + "return v + readch seen - 2;"));
    }

    @Test
    void theCamelCaseSpellingIsNotAMember() {
        assertThrows(PolyglotException.class,
                () -> run("return await eight().onSuccess(|int x| -> { return; });"));
    }
}
