package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A callable whose declared result is a Future means the same with and without
 * a loop in its body: the body finishes before the caller goes on, the caller
 * gets the Future that the body returned, and `await f()` owns a `task { }`
 * that the call started.
 */
@Timeout(30)
final class CallableReturningTaskTest {
    private static final String LOOP = "let mut int i = 0; while (i < 3) { set i <- i + 1; } ";
    private static final String NOTE = "fnc note(Channel<int> log): void { val kept = try writech log, 1; return; }\n";
    /** Signal registration before waiting forever. Cancellation then sends the retirement message. */
    private static final String WAITING = "return task { defer note(log); val ready = try writech log, 7; val Channel<int> never = Channel.new<int>(1);"
            + " return readch never; };";

    @ParameterizedTest
    @ValueSource(strings = {
            "while (i < n) { set i <- i + 1; }",
            "for (const x of [1, 2, 3]) { set i <- i + x; }",
            "do { set i <- i + 1; } while (i < n);",
            ""})
    void aReturnedTaskCanBeCancelled(String loop) throws Exception {
        assertEquals("#cancelled", run("""
                fnc f(int n): Future<int> {
                  let mut int i = 0;
                  %s
                  return task { await sleep(60000); return n; };
                }
                """.formatted(loop), """
                val Future<int> x = f(2);
                x.cancel();
                val how = await x.get_done();
                stdio.stdout.write(how);
                """));
    }

    @Test
    void soCanOneFromAnyKindOfCallable() throws Exception {
        assertEquals("method static module interface value forwarded direct", run("""
                fnc f(int n): Future<int> { LOOP return task { await sleep(60000); return n; }; }
                fnc forwarded(int n): Future<int> { return f(n); }
                define module ops as
                  pub fnc inside(int n): Future<int> { LOOP return task { await sleep(60000); return n; }; }
                end
                define interface Work as
                  mtd go(int n): Future<int>;
                end
                define class K implements Work as
                  pub mtd go(int n): Future<int> { LOOP return task { await sleep(60000); return n; }; }
                  pub static fnc make(int n): Future<int> { LOOP return task { await sleep(60000); return n; }; }
                end
                fnc through(borrow Work w): void { val Future<int> x = w.go(1); x.cancel(); return; }
                """.replace("LOOP ", LOOP), """
                val k = new K();
                val Future<int> a = k.go(1); a.cancel(); stdio.stdout.write("method ");
                val Future<int> b = K.make(1); b.cancel(); stdio.stdout.write("static ");
                val Future<int> c = ops.inside(1); c.cancel(); stdio.stdout.write("module ");
                through(borrow! k); stdio.stdout.write("interface ");
                val g = f;
                val Future<int> d = g(1); d.cancel(); stdio.stdout.write("value ");
                val Future<int> e = forwarded(1); e.cancel(); stdio.stdout.write("forwarded ");
                f(1).cancel(); stdio.stdout.write("direct");
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {LOOP, ""})
    void theBodyFinishesBeforeTheCallerGoesOn(String loop) throws Exception {
        assertEquals("body caller 7", run("""
                fnc f(int n): Future<int> { %s stdio.stdout.write("body "); return task { return n; }; }
                """.formatted(loop), """
                val Future<int> x = f(7);
                stdio.stdout.write("caller ");
                stdio.stdout.write(await x);
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {LOOP, ""})
    void aFailingBodyFailsTheCall(String loop) throws Exception {
        assertEquals("caught", run("""
                fnc f(int n): Future<int> {
                  %s
                  if n > 0; do throw new Error("boom"); fi
                  return task { return n; };
                }
                """.formatted(loop), """
                try { val Future<int> x = f(1); stdio.stdout.write("after"); }
                catch (e) { stdio.stdout.write("caught"); }
                """));
    }

    /** `await f()` owns what the call started, however the call got there. */
    @ParameterizedTest
    @ValueSource(strings = {
            "fnc f(Channel<int> log): Future<int> { WAITING }",
            "fnc f(Channel<int> log): Future<int> { LOOP WAITING }",
            "susp fnc f(Channel<int> log): Future<int> { await sleep(2); WAITING }",
            "fnc g(Channel<int> log): Future<int> { LOOP WAITING }\nfnc f(Channel<int> log): Future<int> { return g(log); }",
            "fnc g(Channel<int> log): Future<int> { LOOP WAITING }\n"
                    + "fnc f(Channel<int> log): Future<int> { LOOP val Future<int> t = g(log); return t; }"})
    void awaitOwnsTheTaskThatTheCallStarted(String declared) throws Exception {
        assertEquals("7 true", run(NOTE + declared.replace("WAITING", WAITING).replace("LOOP ", LOOP), """
                val Channel<int> log = Channel.new<int>(4);
                val Future<int> t = task { return await f(log); };
                val int started = readch log;
                stdio.stdout.write(started);
                stdio.stdout.write(" ");
                t.cancel();
                val how = await t.get_done();
                val Option<int> retired = try readch log;
                stdio.stdout.write(retired.is_some());
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {LOOP, ""})
    void aTaskThatTheCallOnlyPassedOnKeepsRunning(String loop) throws Exception {
        assertEquals("7", run("fnc f(Future<int> t): Future<int> { " + loop + "return t; }", """
                val Channel<int> go = Channel.new<int>(1);
                val Channel<int> out = Channel.new<int>(1);
                val Future<int> inner = task { val int g = readch go; writech out, g; return g; };
                val Future<int> t = task { return await f(inner); };
                await sleep(60);
                t.cancel();
                val how = await t.get_done();
                writech go, 7;
                stdio.stdout.write(readch out);
                """));
    }

    @Test
    void cancellingTheCallerStopsABodyThatIsStillLooping() throws Exception {
        assertEquals("true", run(NOTE + """
                fnc f(Channel<int> log): Future<int> {
                  defer note(log);
                  while (true) { }
                  return task { return 1; };
                }
                """, """
                val Channel<int> log = Channel.new<int>(1);
                val Future<int> t = task { val Future<int> x = f(log); return await x; };
                await sleep(50);
                t.cancel();
                val how = await t.get_done();
                val Option<int> stopped = try readch log;
                stdio.stdout.write(stopped.is_some());
                """));
    }

    @Test
    void combinatorsSeeTheRealTask() throws Exception {
        assertEquals("5 true", run(NOTE + """
                fnc f(Channel<int> log, int ms): Future<int> { LOOP return task { defer note(log); await sleep(ms); return ms; }; }
                """.replace("LOOP ", LOOP), """
                val Channel<int> log = Channel.new<int>(4);
                stdio.stdout.write(await Future.first([f(log, 5), f(log, 60000)]));
                val int a = readch log;
                val int b = readch log;
                stdio.stdout.write(" true");
                """));
    }

    @Test
    void mapLimitOwnsATaskFromAWorkerWithALoop() throws Exception {
        assertEquals("14 true true", runLinked(NOTE + "fnc f(Channel<int> log): Future<int> { " + LOOP + WAITING + " }", """
                val Channel<int> log = Channel.new<int>(4);
                val Future<List<int>> t = task {
                  return await future.map_limit([log, log], 2, susp |Channel<int> one| : int -> await f(one));
                };
                val int first = readch log;
                val int second = readch log;
                stdio.stdout.write(first + second);
                stdio.stdout.write(" ");
                t.cancel();
                val how = await t.get_done();
                val a = try readch log;
                val b = try readch log;
                stdio.stdout.write(a.is_some());
                stdio.stdout.write(" ");
                stdio.stdout.write(b.is_some());
                """));
    }

    @Test
    void chainedCallsAndLongForwardingStillWork() throws Exception {
        assertEquals("5 7", run("""
                fnc f(int n): Future<int> { LOOP return task { return n + 1; }; }
                fnc down(int n): Future<int> { if n > 0; do return down(n - 1); fi return task { return 7; }; }
                """.replace("LOOP ", LOOP), """
                val Future<int> s = task { return 4; };
                val Future<int> x = s.flat_map(|int v| : Future<int> -> f(v));
                stdio.stdout.write(await x);
                stdio.stdout.write(" ");
                stdio.stdout.write(await down(2000));
                """));
    }

    @Test
    void itWorksInsideAnActor() throws Exception {
        assertEquals("7 5", run("""
                define actor A as
                  mtd f(int n): Future<int> { LOOP return task { return n + 1; }; }
                  susp receive(ActorMail<int> mail): void {
                    val Future<int> x = self.f(mail.value);
                    self.send(await x);
                    val Future<int> y = self.f(9);
                    y.cancel();
                    self.send(5);
                    self.end();
                    return;
                  }
                end
                """.replace("LOOP ", LOOP), """
                val a = spawn A();
                await a.get_ready();
                a.send(6);
                val r = (await a.outputs.next()).value.unwrap();
                val q = (await a.outputs.next()).value.unwrap();
                stdio.stdout.write(r.value);
                stdio.stdout.write(" ");
                stdio.stdout.write(q.value);
                await a.get_done();
                """));
    }

    /** A Future that no task made is still not cancellable, and says so. */
    @Test
    void aBorrowedFutureStaysBorrowed() {
        PolyglotException refused = assertThrows(PolyglotException.class, () -> run(
                "fnc f(int n): Future<int> { " + LOOP + "return Future.all([task { return n; }]).map(|List<int> v| : int -> v[0]); }",
                "val Future<int> x = f(1); x.cancel();"));
        assertTrue(refused.getMessage().contains("only available on a task"), refused.getMessage());
    }

    /** A cancelled task withdraws the channel operation that it waits for. */
    @ParameterizedTest
    @ValueSource(strings = {
            "return readch ch;",
            "return << ch;",
            "return read_or_zero(ch);",
            "task scope { val Future<int> c = task { return readch ch; }; } return 1;",
            "return await select { when readch ch: int v -> v; };"})
    void aCancelledReaderTakesNoItem(String waiting) throws Exception {
        assertEquals("5", run("""
                susp fnc read_or_zero(Channel<int> ch): int { try { return readch ch; } catch (e) { return 0; } }
                """, """
                val Channel<int> ch = Channel.new<int>(1);
                val Future<int> t = task { %s };
                await sleep(20);
                t.cancel();
                val how = await t.get_done();
                writech ch, 5;
                stdio.stdout.write(readch ch);
                """.formatted(waiting)));
    }

    @Test
    void aCancelledWriterDeliversNoItem() throws Exception {
        assertEquals("1 8", run("", """
                val Channel<int> ch = Channel.new<int>(1);
                writech ch, 1;
                val Future<int> t = task { writech ch, 2; return 0; };
                await sleep(20);
                t.cancel();
                val how = await t.get_done();
                stdio.stdout.write(readch ch);
                writech ch, 8;
                stdio.stdout.write(" ");
                stdio.stdout.write(readch ch);
                """));
    }

    private static String program(String declarations, String body) {
        return declarations + "\npub suspends routine main(): void {\n" + body + "  return;\n}\n";
    }

    private static String runLinked(String declarations, String body) throws Exception {
        return LinkedGuest.run("import module future from \"atto.std/future\";\n" + program(declarations, body));
    }

    private static String run(String declarations, String body) throws Exception {
        String text = program(declarations, body);
        Source source = Source.newBuilder(OresLanguage.ID, text, "callable-returning-task.atto")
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
