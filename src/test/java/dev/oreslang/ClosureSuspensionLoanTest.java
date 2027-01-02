package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A suspension point is a loan fence (atto-spec decisions/2026-12-22-suspension.md),
 * also when the suspension is inside a function value that the callable only
 * calls indirectly. Every rejected program has a twin whose closure does not
 * suspend, so a rejection cannot come from an unrelated rule.
 */
final class ClosureSuspensionLoanTest {
    private static final List<String> SUSPENSIONS = List.of(
            "rt cooperate; return 1;",
            "val Channel<int> ch = Channel.new<int>(1); writech ch, 1; return 1;",
            "return pause();",
            "return pause_twice();");
    private static final String NO_SUSPENSION = "return 1;";

    /** Name, declarations, statements that make the callee, and the call. BODY is the closure body. */
    private record Shape(String name, String declarations, String setup, String call) {
        String program(String body, String loan, String use) {
            String declared = body.contains("pause") ? """
                    fnc pause(): int { rt cooperate; return 1; }
                    fnc pause_twice(): int { return pause() + pause(); }
                    """ : "";
            return ("""
                    define class C as
                      pub let int x = 1;
                    end
                    """ + declared + declarations + """
                    pub susp fnc main(): int {
                      let mut C c = new C();
                      SETUP
                      LOAN
                      val int t = CALL;
                      USE
                      return t;
                    }
                    """).replace("SETUP", setup).replace("CALL", call)
                    .replace("LOAN", loan).replace("USE", use).replace("BODY", body);
        }
    }

    private static final List<Shape> SHAPES = List.of(
            new Shape("direct", "", "val f = || -> int { BODY };", "f()"),
            new Shape("alias", "", "val f = || -> int { BODY }; val g = f;", "g()"),
            new Shape("returned", "fnc mk(): Fnc<int> { return || -> int { BODY }; }\n", "val f = mk();", "f()"),
            new Shape("array", "", "val fs = [|| -> int { BODY }];", "fs[0]()"),
            new Shape("callback parameter", "fnc run(Fnc<int> f): int { return f(); }\n", "",
                    "run(|| -> int { BODY })"),
            new Shape("callback passed on", "fnc run(Fnc<int> f): int { return f(); }\n"
                    + "fnc outer(Fnc<int> f): int { return run(f); }\n", "", "outer(|| -> int { BODY })"),
            new Shape("closure that calls a closure", "", "val f = || -> int { BODY }; val g = || -> int { return f(); };",
                    "g()"),
            new Shape("called where it is written", "", "", "(|| -> int { BODY })()"),
            new Shape("field", "define class Holder as pub val Fnc<int> run; "
                    + "constructor(rebind Fnc<int> f) { self.run = take! f; } end\n",
                    "val h = new Holder(|| -> int { BODY });", "h.run()"),
            new Shape("pipeline stage", "", "", "1 |> (|int n| -> int { BODY })"),
            // Only one of the two closures may suspend, and a branch picks one at run time.
            new Shape("conditional, suspending first", "", "val quick = || -> int { return 2; }; val slow = || -> int { BODY }; "
                    + "val f = c.x > 0 ? slow : quick;", "f()"),
            new Shape("conditional, suspending last", "", "val quick = || -> int { return 2; }; val slow = || -> int { BODY }; "
                    + "val f = c.x > 0 ? quick : slow;", "f()"),
            new Shape("conditional named function", "fnc quick(): int { return 2; }\nfnc slow(): int { BODY }\n",
                    "val f = c.x > 0 ? quick : slow;", "f()"),
            new Shape("assigned in one branch", "", "let mut Fnc<int> f = || -> int { return 2; }; "
                    + "if c.x > 0 do set f <- || -> int { BODY }; fi", "f()"),
            new Shape("returned by one branch", "fnc pick(int n): Fnc<int> { if n > 0 do return || -> int { BODY }; fi "
                    + "return || -> int { return 2; }; }\n", "val f = pick(c.x);", "f()"));

    static Stream<Shape> shapes() { return SHAPES.stream(); }

    private static void rejects(String program) {
        var error = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(program), program);
        assertTrue(error.getMessage().contains("E_LOAN_SUSPEND"), error.getMessage() + "\n" + program);
    }

    private static void accepts(String program) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program), program);
    }

    @ParameterizedTest
    @MethodSource("shapes")
    void aLoanCannotCrossASuspendingFunctionValue(Shape shape) {
        for (String body : SUSPENSIONS) {
            rejects(shape.program(body, "val w = borrow! mut c;", "w.x = 5;"));
            rejects(shape.program(body, "val r = borrow! c;", "val int after = r.x;"));
        }
    }

    @ParameterizedTest
    @MethodSource("shapes")
    void aFunctionValueThatDoesNotSuspendMayRunUnderALoan(Shape shape) {
        accepts(shape.program(NO_SUSPENSION, "val w = borrow! mut c;", "w.x = 5;"));
        accepts(shape.program(NO_SUSPENSION, "val r = borrow! c;", "val int after = r.x;"));
    }

    @ParameterizedTest
    @MethodSource("shapes")
    void aSuspendingFunctionValueMayRunBeforeTheLoan(Shape shape) {
        for (String body : SUSPENSIONS) {
            accepts(shape.program(body, "", "val w = borrow! mut c; w.x = 5;"));
        }
    }

    private static String locked(String closureBody, String critical) {
        return """
                pub susp fnc main(): int {
                  val m = Mutex.new(0);
                  val f = || -> int { BODY };
                  CRITICAL
                  return 1;
                }
                """.replace("BODY", closureBody).replace("CRITICAL", critical);
    }

    @Test
    void aMutexIsNotHeldAcrossASuspendingFunctionValue() {
        for (String critical : List.of(
                "m.with_lock(|v| -> { val int t = f(); return; });",
                "val held = m.lock(); val int t = f(); held.release();")) {
            accepts(locked(NO_SUSPENSION, critical));
            rejects(locked("rt cooperate; return 1;", critical));
        }
    }

    @Test
    void aNamedFunctionUsedAsAValueKeepsItsSuspension() {
        String program = """
                define class C as
                  pub let int x = 1;
                end
                fnc named(): int { BODY }
                fnc run(Fnc<int> f): int { return f(); }
                pub susp fnc main(): int {
                  let mut C c = new C();
                  val w = borrow! mut c;
                  val int t = run(named);
                  w.x = 5;
                  return t;
                }
                """;
        accepts(program.replace("BODY", NO_SUSPENSION));
        rejects(program.replace("BODY", "rt cooperate; return 1;"));
    }

    private static String worker(String setup, String before, String call, String after, String argument) {
        return """
                define class Box as pub int v; constructor(int b) { self.v = b; } end
                susp fnc slow(int x): int { await sleep(1); return x * 2; }
                fnc start(int n): Future<int> { return task { await sleep(1); return n; }; }
                fnc run(Sendable<fnc(int) -> int> worker): Future<int> {
                  return task { SETUP BEFORE val int a = CALL; AFTER };
                }
                pub susp fnc main(): int { return await run(ARGUMENT); }
                """.replace("SETUP", setup).replace("BEFORE", before).replace("CALL", call)
                .replace("AFTER", after).replace("ARGUMENT", argument);
    }

    /** A call of a {@code Sendable} function awaits the task that it returns. */
    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "'' # worker(4)",
            "val w = worker; # w(4)",
            "val ws = [worker]; # ws[0](4)",
            "'' # 4 |> worker"})
    void aLoanDoesNotCrossACallOfASendableFunction(String setup, String call) {
        String lend = "val c = new Box(1); val b = borrow! c;";
        String lock = "val m = Mutex.new(0); val g = m.lock();";
        for (String argument : List.of(
                "slow",
                "susp |int x| -> slow(x)",
                "susp |int x| : int -> { await sleep(1); return x; }",
                "susp |int x| : int -> { task scope { val Future<void> k = task { await sleep(1); return; }; } return x; }",
                "|int x| -> x + 1")) {
            rejects(worker(setup, lend, call, "return a + b.v;", argument));
            rejects(worker(setup, lend.replace("borrow!", "borrow! mut").replace("val c", "val mut c"),
                    call, "return a + b.v;", argument));
            rejects(worker(setup, lock, call, "g.release(); return a;", argument));
            accepts(worker(setup, "", call, lend + " return a + b.v;", argument));
            accepts(worker(setup, "", call, lock + " g.release(); return a;", argument));
        }
    }

    /** The argument is lent only while the caller waits for the worker. */
    @Test
    void aSendableFunctionMayBorrowItsOwnArgument() {
        accepts("""
                susp fnc slow(string x): int { await sleep(1); return 1; }
                fnc run<T: Sendable, U: Sendable>(T item, Sendable<fnc(T) -> U> worker): Future<U> {
                  return task { return worker(item); };
                }
                pub susp fnc main(): int { return await run("a", slow); }
                """);
    }

    /** The started task suspends; the code that starts or cancels it does not. */
    @Test
    void startingOrCancellingATaskDoesNotSuspend() {
        String lent = """
                define class Box as pub int v; constructor(int b) { self.v = b; } end
                fnc start(int n): Future<int> { return task { await sleep(1); return n; }; }
                pub susp fnc main(): int {
                  val s = start; val f = start(1);
                  val c = new Box(1); val b = borrow! c;
                  ACTION
                  return b.v;
                }
                """;
        accepts(lent.replace("ACTION", "val g = start(2);"));
        accepts(lent.replace("ACTION", "val g = s(2);"));
        accepts(lent.replace("ACTION", "f.cancel();"));
        rejects(lent.replace("ACTION", "val r = await f;"));
        rejects(lent.replace("ACTION", "val int r = await start(2);"));
    }

    /** A method that gets no function runs none, whatever closures the program has. */
    @Test
    void aBuiltInMethodMayRunUnderALoan() {
        accepts("""
                define class Keeper as
                  let mut Array<Future<int>> waits;
                  constructor() { self.waits = new Array<Future<int>>(); }
                  pub fnc keep(mut self)(rebind Future<int> wait): void { self.waits.add(take! wait); return; }
                end
                fnc pause(): int { rt cooperate; return 1; }
                pub susp fnc main(): int {
                  val f = || -> int { return pause(); };
                  val g = susp || : int -> { await sleep(1); return 1; };
                  let mut Keeper k = new Keeper();
                  k.keep(task { await sleep(1); return 1; });
                  return f();
                }
                """);
    }

    /** A plain function type cannot hold a {@code susp} closure, so its call does not reach one. */
    @Test
    void aPlainFunctionFieldMayRunUnderALoanDespiteASuspClosure() {
        String program = """
                define class Source as
                  let (fnc() => int) source;
                  constructor(rebind (fnc() => int) source) { self.source = take! source; }
                  pub fnc open(): int { return self.source(); }
                end
                pub susp fnc main(): int {
                  val later = susp || : int -> { await sleep(1); return 1; };
                  val s = new Source(|| : int -> { BODY });
                  return s.open();
                }
                """;
        accepts(program.replace("BODY", NO_SUSPENSION));
        rejects(program.replace("BODY", "rt cooperate; return 1;"));
    }

    /** The callback of a future runs in a task of its own, not in the caller. */
    @Test
    void aFutureCallbackDoesNotSuspendItsCaller() {
        String program = """
                define class Box as pub int v; constructor(int b) { self.v = b; } end
                fnc pause(): int { rt cooperate; return 1; }
                fnc start(): Future<int> { return task { await sleep(1); return 1; }; }
                pub susp fnc main(): int {
                  val f = || -> int { return pause(); };
                  val started = start();
                  val c = new Box(1); val b = borrow! c;
                  CALL
                  return b.v;
                }
                """;
        accepts(program.replace("CALL", "val later = started.map(|int x| : int -> x + 1);"));
        rejects(program.replace("CALL", "val int now = f();"));
    }
}
