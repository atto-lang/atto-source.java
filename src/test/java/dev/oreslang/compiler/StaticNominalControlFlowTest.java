package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.GuestFinally;
import dev.oreslang.runtime.TrapFailurePolicy;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code do match}, {@code match} as a value, {@code maybe}, {@code try … finally} in directly
 * compiled programs. Each program also runs in the evaluator, and both must give the same result.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class StaticNominalControlFlowTest {
    @TempDir Path root;

    /** {@code over_by(1)} fails with an ordinary error, which a catch can take. */
    private static final String SUPPORT = """
            fnc over_by(int n): int { let int big = 9223372036854775807; return big + n; }
            fnc half(int n): Result<int, string> { if n > 0 do return Ok(n); fi return Err("no"); }
            fnc some(int n): Option<int> { if n > 0 do return Some(n); fi return None; }
            define class P as pub let mut int v = 42; end
            fnc pack(bool full): Option<P> { if full do return Some(new P()); fi return None; }
            fnc eat(rebind P p): int { return p.v; }
            fnc bump(mut P p): int { p.v = p.v * 3; return p.v; }
            """;

    private static Arguments of(String name, Object expected, String source) { return Arguments.of(name, expected, source); }

    static List<Arguments> matches() {
        return List.of(
            of("a statement match returns from the function", 42L, """
                fnc f(int n): int { do match n over on 1 -> { return 42; } on 2 -> { return 7; } on _ -> { } end return 0; }
                pub fnc main(): int { return f(1) + f(3); }
                """),
            of("a statement match without a default", 43L, """
                fnc f(bool b): int { do match b over on true -> { return 1; } on false -> { return 42; } end }
                pub fnc main(): int { return f(true) + f(false); }
                """),
            of("break and continue leave the loop around", 42L, """
                pub fnc main(): int {
                  let int i = 0; let int seen = 0;
                  while true do
                    set i <- i + 1;
                    do match i over on 3 -> { continue; } on 9 -> { break; } on _ -> { set seen <- seen + 1; } end
                  done
                  return i * 4 + seen - 1;
                }
                """),
            of("a tail call in an arm uses no stack", 14L, """
                fnc f(int n): int { do match n over on 0 -> { return 7; } on _ -> { return f(n - 1); } end }
                fnc g(int n): int { return match n over on 0 -> 7, on _ -> g(n - 1) end; }
                pub fnc main(): int { return f(20000) + g(20000); }
                """),
            of("a value match", 42L, """
                pub fnc main(): int { let string s = "b"; let int r = match s over on "a" -> 1, on "b" -> 42, on _ -> 3 end; return r; }
                """),
            of("a name for the value", 42L, """
                pub fnc main(): int { let int n = 40; let int r = match n over on 1 -> 1, on m -> m + 2 end; return r; }
                """),
            of("guards in order", 3142L, """
                fnc k(int n): int { return match first n over on m when m > 9 -> 1, on 5 when n < 2 -> 2, on m when m eq 5 -> 42, on _ -> 3 end; }
                pub fnc main(): int { return k(5) + 100 * k(10) + 1000 * k(1); }
                """),
            of("what stands before a match runs first", 30L, """
                pub fnc main(): int {
                  let mut p = new P(); p.v = 1;
                  return bump(borrow! p) + match bump(borrow! p) over on 9 -> bump(borrow! p), on _ -> 0 end;
                }
                """),
            of("a match inside a match", 42L, """
                pub fnc main(): int {
                  let int n = 2;
                  return match match n over on 2 -> 5, on _ -> 6 end over on 5 -> match n over on 1 -> 0, on _ -> 42 end, on _ -> 1 end;
                }
                """),
            of("a match in a loop condition", 5L, """
                pub fnc main(): int { let int i = 0; while match i over on 5 -> false, on _ -> true end do set i <- i + 1; done return i; }
                """),
            of("Ok and Err", 44L, """
                pub fnc main(): int {
                  let int r = match half(42) over on Ok(v) -> v, on Err(s) -> 0 end;
                  do match half(0) over on Ok(v) -> { return v; } on Err(s) -> { return r + s.length; } end
                }
                """),
            of("a literal inside a constructor", 142L, """
                fnc f(int n): int { do match half(n) over on Ok(3) -> { return 42; } on Ok(v) -> { return v; } on Err(_) -> { return 1; } end }
                pub fnc main(): int { return f(3) + f(99) + f(0); }
                """),
            of("an object from an Option belongs to the arm", 42L, """
                pub fnc main(): int { do match pack(true) over on Some(p) -> { return eat(take! p); } on None -> { return 1; } end }
                """),
            of("a new object from each arm", 45L, """
                fnc make(int n): P { return match n over on 1 -> new P(), on _ -> new P() end; }
                pub fnc main(): int { let mut p = match 1 over on 1 -> make(1), on _ -> new P() end; p.v = p.v + 3; return p.v; }
                """),
            of("loans that start in an arm", 42L, """
                pub fnc main(): int {
                  let mut a = new P(); let mut b = new P(); b.v = 40;
                  let c <- a;
                  do match b.v over on 40 -> { set c <- b; } on _ -> { } end
                  return c.v + 2;
                }
                """));
    }

    static List<Arguments> maybes() {
        return List.of(
            of("maybe gives the value or the handler's", 4198L, """
                fnc g(int a, int b): int { return maybe Ok(x) ?= half(a); Ok(y) ?= half(b); x + y; else Err(s) -> 0 - 1; end; }
                pub fnc main(): int { return g(20, 22) * 100 + g(0, 1) + g(1, 0); }
                """),
            of("do maybe is a statement", 49L, """
                fnc g(int a): int { let int r = 0; do maybe Some(x) ?= some(a); set r <- x; else None -> { set r <- 9; } end return r; }
                pub fnc main(): int { return g(40) + g(0); }
                """),
            of("maybe does not catch an error", 5L, """
                fnc g(): int { do maybe Ok(x) ?= half(over_by(1)); return x; else Err(s) -> { return 1; } end }
                pub fnc main(): int { try return g(); catch (Error e) return 5; end }
                """));
    }

    static List<Arguments> cleanups() {
        return List.of(
            of("finally after a normal end", 11L, """
                pub fnc main(): int { let int r = 0; try set r <- 1; finally set r <- r + 10; end return r; }
                """),
            of("the braced form is the same", 52L, """
                pub fnc main(): int { let int r = 0; try { set r <- over_by(1); } catch (Error e) { set r <- 2; } finally { set r <- r + 50; } return r; }
                """),
            of("the result is fixed before finally", 1L, """
                pub fnc main(): int { let int r = 1; try return r; finally set r <- 9; end }
                """),
            of("finally runs after catch returns", 42L, """
                fnc g(mut P p): int { try p.v = over_by(1); return 1; catch (Error e) return p.v + 2; finally p.v = 0; end }
                pub fnc main(): int { let mut p = new P(); p.v = 40; let int a = g(borrow! p); return a + p.v; }
                """),
            of("finally without catch passes the error on", 47L, """
                fnc g(mut P p): int { try return over_by(1); finally p.v = 40; end }
                pub fnc main(): int { let mut p = new P(); try let int z = g(borrow! p); return z; catch (Error e) return p.v + 7; end }
                """),
            of("finally on break", 33L, """
                pub fnc main(): int { let int r = 0; while true do try set r <- r + 1; if r > 20 do break; fi finally set r <- r + 10; end done return r; }
                """),
            of("finally on continue", 43L, """
                pub fnc main(): int {
                  let int r = 0; let int i = 0;
                  while i < 4 do set i <- i + 1; try if i eq 2 do continue; fi set r <- r + 1; finally set r <- r + 10; end done
                  return r;
                }
                """),
            of("finally inside finally", 321L, """
                pub fnc main(): int { let int r = 0; try set r <- 1; finally try set r <- r + 20; finally set r <- r + 300; end end return r; }
                """),
            of("an error in finally can be caught", 42L, """
                pub fnc main(): int { let int r = 0; try try set r <- 1; finally set r <- over_by(1); end catch (Error e) set r <- 42; end return r; }
                """),
            of("an error that finally handles itself", 47L, """
                pub fnc main(): int {
                  let int r = 0;
                  try try set r <- over_by(1); finally try set r <- over_by(2); catch (Error e) set r <- 5; end end
                  catch (Error e) set r <- r + 42; end
                  return r;
                }
                """),
            of("two errors at once are not caught", "error", """
                pub fnc main(): int { let int r = 0; try try set r <- over_by(2); finally set r <- over_by(1); end catch (Error e) set r <- 42; end return r; }
                """),
            of("stack exhaustion is not caught", "error", """
                fnc deep(int n): int { return 1 + deep(n + 1); }
                pub fnc main(): int { let int r = 0; try set r <- deep(0); catch (Error e) set r <- 7; finally set r <- over_by(1); end return r; }
                """),
            of("a call in try returns to its try", 20L, """
                fnc f(int n): int {
                  try
                    if n eq 0 do return over_by(1); fi
                    return f(n - 1);
                  catch (Error e)
                    if n < 2 do return over_by(1); fi
                    return n * 10;
                  end
                }
                pub fnc main(): int { return f(3); }
                """),
            of("finally for every call", 30L, """
                fnc f(int n, mut P p): int { try if n eq 0 do return 0; fi return f(n - 1, borrow! p); finally p.v = p.v + 10; end }
                pub fnc main(): int { let mut p = new P(); p.v = 0; let int z = f(2, borrow! p); return p.v + z; }
                """),
            of("try inside an arm and match inside finally", 49L, """
                pub fnc main(): int {
                  let int r = 0;
                  do match 1 over
                    on 1 -> { try set r <- over_by(1); catch (Error e) set r <- r + 2; finally set r <- r + match r over on 2 -> 47, on _ -> 1 end; end }
                    on _ -> { set r <- 5; }
                  end
                  return r;
                }
                """));
    }

    private Object run(String source) throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), source), output = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            return loader.loadClass(generated.binaryName()).getMethod("run").invoke(null);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource({"matches", "maybes", "cleanups"})
    void bothGiveTheSameResult(String name, Object expected, String source) throws Exception {
        String program = SUPPORT + source;
        boolean fails = expected.equals("error");
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source text = Source.newBuilder("ores", program, "main.atto").build();
            if (fails) assertThrows(PolyglotException.class, () -> context.eval(text));
            else assertEquals(expected, context.eval(text).asLong());
        }
        if (fails) assertThrows(InvocationTargetException.class, () -> run(program));
        else assertEquals(expected, run(program));
    }

    private void refused(String reason, String source) {
        var refusal = assertThrows(IllegalArgumentException.class, () -> run(SUPPORT + source), source);
        assertTrue(refusal.getMessage().contains(reason), refusal::toString);
    }

    /** Outside an actor a panic runs cleanup, inside one it does not. An ordinary error always does. */
    @Test
    void aPanicInsideAnActorRunsNoCleanup() throws Exception {
        Throwable panic = new StackOverflowError();
        Throwable error = dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                dev.oreslang.runtime.GuestErrorValue.optionUnwrap());
        assertFalse(GuestFinally.skipped(panic));
        assertFalse(GuestFinally.skipped(error));
        assertFalse(GuestFinally.skipped(null));
        try (var runtime = new ActorRuntime()) {
            var seen = new CompletableFuture<List<Boolean>>();
            var actor = runtime.<String>spawnShared(() -> (message, context) -> seen.complete(List.of(
                    GuestFinally.skipped(panic), GuestFinally.skipped(error), GuestFinally.skipped(null))));
            actor.send("go");
            assertEquals(List.of(true, false, false), seen.get(20, TimeUnit.SECONDS));
            actor.stop();
        }
    }

    /** The second of two ordinary errors replaces the first, and inside an actor it is a panic. */
    @Test
    void aSecondErrorFromFinally() throws Exception {
        var first = ordinary();
        var second = ordinary();
        assertSame(second, assertThrows(RuntimeException.class, () -> GuestFinally.failed(first, second)));
        try (var runtime = new ActorRuntime()) {
            var seen = new CompletableFuture<List<Throwable>>();
            var alone = ordinary();
            var actor = runtime.<String>spawnShared(() -> (message, context) -> seen.complete(List.of(
                    assertThrows(RuntimeException.class, () -> GuestFinally.failed(ordinary(), ordinary())),
                    assertThrows(RuntimeException.class, () -> GuestFinally.failed(null, alone)))));
            actor.send("go");
            var failures = seen.get(20, TimeUnit.SECONDS);
            assertTrue(failures.get(0).getMessage().startsWith(GuestFinally.SECOND_ERROR), failures::toString);
            assertTrue(TrapFailurePolicy.isPanic(failures.get(0), StackOverflowError.class));
            assertSame(alone, failures.get(1));
            actor.stop();
        }
    }

    private static RuntimeException ordinary() {
        return dev.oreslang.runtime.GuestOrdinaryThrow.signal(dev.oreslang.runtime.GuestErrorValue.optionUnwrap());
    }

    @Test
    void whatIsRefused() {
        refused("finally is cleanup-only", """
                pub fnc main(): int { while true do try over_by(0); finally break; end done return 1; }
                """);
        refused("match arm needs an owned object", """
                pub fnc main(): int { let a = new P(); let b = match 1 over on 1 -> a, on _ -> new P() end; return b.v; }
                """);
    }
}
