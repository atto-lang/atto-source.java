package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code Sendable<fnc(...) -> R>} parameters (atto-spec generic-callables-v1):
 * which functions they accept, and that the calling task owns what a call
 * starts. Also cancellation of a task that waits at a {@code task scope}.
 */
@Timeout(30)
final class SendableFunctionTest {
    private static final String HELPERS = """
            susp fnc slow(int x): int { await sleep(2); return x * 2; }
            fnc quick(int x): int { return x * 2; }
            fnc future(int x): Future<int> { return task { await sleep(2); return x * 2; }; }
            define class Counter as pub int base; constructor(int b) { self.base = b; } pub add(int x): int { return self.base + x; } end
            fnc run<T: Sendable, U: Sendable>(T item, Sendable<fnc(T) -> U> worker): Future<U> {
              return task { return worker(item); };
            }
            fnc both(Sendable<fnc(int) -> int> worker): Future<int> {
              return task {
                val one = task { return worker(1); };
                val two = task { return worker(2); };
                return await one + await two;
              };
            }
            fnc sum<U: Sendable>(List<Sendable<fnc() -> U>> steps): Future<int> {
              return task {
                let mut int count = 0;
                for (const step of steps) { val U one = step(); set count <- count + 1; }
                return count;
              };
            }
            fnc forward(Sendable<fnc(int) -> int> worker): Future<int> { return both(worker); }
            fnc note(Channel<string> log, string text): void { val a = try writech log, text; return; }
            susp fnc hang(Channel<string> log): int {
              writech log, "s";
              defer note(log, "c");
              await sleep(60000);
              return 1;
            }
            fnc start(Channel<string> log): Future<int> { return task { return hang(log); }; }
            fnc pass(Future<int> f): Future<int> { return f; }
            define class Plain as pub run(int x, Sendable<fnc(int) -> int> w): Future<int> { return task { return w(x); }; } end
            define module ops as pub fnc run_one(int x, Sendable<fnc(int) -> int> w): Future<int> { return task { return w(x); }; } end
            """;

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "await run(4, quick)                                              # 8",
            "await run(4, slow)                                               # 8",
            "await run(4, future)                                             # 8",
            "await run(4, |int x| -> x + k)                                   # 7",
            "await run(4, susp |int x| -> slow(x))                            # 8",
            "await run(4, susp |int x| : int -> slow(x) + k)                  # 11",
            "await run(4, susp |int x| : int -> { await sleep(1); return x; }) # 4",
            "await run(4, |int x| : int -> { val c = new Counter(x); return c.add(1); }) # 5",
            "await run(text, |string x| -> text + x)                          # aa",
            "await both(slow)                                                 # 6",
            "await forward(|int x| -> x + k)                                  # 9",
            "await new Plain().run(4, |int x| -> x + k)                       # 7",
            "await ops.run_one(4, |int x| -> x + k)                               # 7",
            "await (quick |> both)                                            # 6",
            "await sum([|| -> k, || -> 3])                                    # 2"})
    void accepts(String call, String printed) throws Exception {
        assertEquals(printed, main("val int k = 3; val string text = \"a\"; stdio.stdout.write(" + call + ");"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "await run(4, |int x| -> c.add(x))               # cannot capture 'c'",
            "await run(4, |int x| -> items.length)           # cannot capture 'items'",
            "await run(4, |int x| : int -> { set n <- n + x; return n; }) # cannot write to 'n'",
            "await new Plain().run(4, |int x| -> c.add(x))   # cannot capture 'c'",
            "await ops.run_one(4, |int x| -> c.add(x))           # cannot capture 'c'",
            "await ((|int x| -> c.add(x)) |> both)           # cannot capture 'c'",
            "await both(|int x| : int -> { val f = || -> c.add(x); return f(); }) # cannot capture 'c'",
            "await both(if k > 0 then (|int x| -> c.add(x)) else quick fi) # what it captured is unknown here",
            "await run(4, kept)                              # what it captured is unknown here",
            "await run(4, 5)                                 # needs a function here",
            "await both(|string x| -> 1)                     # STRING",
            "items.map(susp |int x| : int -> slow(x))        # E_EFFECT"})
    void refuses(String call, String why) {
        PolyglotException error = assertThrows(PolyglotException.class, () -> main("""
                stdio.stdout.write("ran");
                val Counter c = new Counter(1); val List<int> items = [1]; let mut int n = 0; val int k = 1;
                val fnc(int) -> int kept = quick;
                """ + "stdio.stdout.write(" + call + ");"));
        assertTrue(error.getMessage().contains(why), error.getMessage());
    }

    @Test
    void callingOneMayWaitSoItNeedsASuspCaller() {
        refusedProgram("fnc bad(Sendable<fnc(int) -> int> w): int { return w(1); }", "E_SUSP_REQUIRED");
    }

    @Test
    void oneCannotBeSentToAnActor() {
        refusedProgram("actor fnc accept(Sendable<fnc(int) -> int> w): void { return; }", "across an actor boundary");
    }

    @Test
    void theTypeNamesAFunction() {
        refusedProgram("fnc bad(Sendable<int> w): int { return 1; }", "takes one function type");
    }

    @Test
    void aFunctionThatThrowsFailsTheCall() throws Exception {
        assertEquals("false", main("""
                val r = await Future.settle(run(1, |int x| : int -> { throw! new Error("no"); }));
                stdio.stdout.write(r.is_ok());
                """));
    }

    /** Each task is cancelled while `hang` waits; its cleanup must have run before the task settles. */
    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "return await run(1, susp |int x| -> hang(log));",
            "return await start(log);",
            "task scope { val Future<void> child = task { val int r = hang(log); return; }; } return 1;",
            "task scope { val Future<int> child = task { return hang(log); }; val int r = await child; } return 1;",
            "task scope { task scope { val Future<void> child = task { val int r = hang(log); return; }; } } return 1;"})
    void cancellingATaskWaitsForTheWorkItOwns(String body) throws Exception {
        assertEquals("Err(#cancelled) c", main("""
                val Channel<string> log = Channel.new<string>(10);
                val Future<int> f = task { %s };
                val string begun = readch log;
                f.cancel();
                stdio.stdout.write(await Future.settle(f));
                val Option<string> cleaned = try readch log;
                stdio.stdout.write(" " + (if cleaned.is_some() then cleaned.unwrap() else "-" fi));
                """.formatted(body)));
    }

    @Test
    void aFutureThatACallOnlyPassesOnStaysObserved() throws Exception {
        assertEquals("Err(#cancelled) running", main("""
                val Channel<string> log = Channel.new<string>(10);
                val Future<int> f = task { val Future<int> own = start(log); return await pass(own); };
                val string begun = readch log;
                f.cancel();
                stdio.stdout.write(await Future.settle(f));
                val Option<string> cleaned = try readch log;
                stdio.stdout.write(if cleaned.is_some() then " cleaned" else " running" fi);
                """));
    }

    private static void refusedProgram(String declaration, String why) {
        PolyglotException error = assertThrows(PolyglotException.class,
                () -> run(declaration + " pub async fnc main(): void { stdio.stdout.write(1); }"));
        assertTrue(error.getMessage().contains(why), error.getMessage());
    }

    private static String main(String body) throws Exception {
        return run(HELPERS + "pub async fnc main(): void {\n" + body + "\n}\n");
    }

    private static String run(String sourceText) throws Exception {
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "sendable-function.atto")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
