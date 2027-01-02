package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `susp fnc(A) => B` values and the lambdas that fill them
 * (atto-spec decisions/2027-01-01-objects-in-lambdas.md).
 */
@Timeout(60)
final class SuspendingFunctionValueTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/suspending-functions");

    private static final String COMMON = """
            define pub class Box as
              pub let mut int n;
              pub constructor(int n) { self.n = n; }
              pub get(): int { return self.n; }
              pub grow(mut self)(): void { set self.n = self.n + 1; return; }
              pub susp fnc later(): int { sleep(1); return self.n; }
              pub susp fnc grow_later(mut self)(): void { sleep(1); set self.n = self.n + 1; return; }
            end
            susp fnc slow(int n): int { await sleep(1); return n + 1; }
            fnc quick(int n): int { return n + 1; }
            susp fnc run((susp fnc(int) => int) f): int { return await f(1); }
            fnc call((fnc(int) => int) f): int { return f(1); }
            """;

    private static String program(String declarations, String body) {
        return COMMON + declarations + "\npub susp fnc main(): int { " + body + " }\n";
    }

    @ParameterizedTest
    @ValueSource(strings = {"suspending_lambdas", "suspending_streams", "lambdas_keep_objects", "probes_in_lambdas", "lends_across_waits"})
    void programsRun(String name) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(PROGRAMS.resolve(name + ".atto"), IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, out);
        assertEquals(Files.readString(PROGRAMS.resolve(name + ".out")), out.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            // Every spelling of the type.
            "susp fnc a((susp fnc(int) -> int) f): int { return await f(1); } # return await a(slow);",
            "susp fnc a((susp (int) => int) f): int { return await f(1); }    # return await a(slow);",
            "susp fnc a(susp Fnc<int, (int)> f): int { return await f(1); }   # return await a(slow);",
            // A call needs no await in a suspending function, as for a declared one.
            " # val f = slow; return f(1);",
            " # val f = susp |int n| -> await slow(n); return await f(1);",
            " # val (susp fnc(int) => int) f = susp |n| -> await slow(n); return await f(1);",
            "fnc make(): susp fnc() => int { return susp || -> 7; } # val f = make(); return await f();",
            // A suspending method may wait while its object is only read.
            " # val b = new Box(1); return await b.later() + b.get();",
            // Making a suspending lambda does not wait, so a borrow may be live meanwhile.
            "fnc make(int k): susp fnc(int) => int { return susp |int n| : int -> { val m = await slow(n); return m + k; }; } "
                    + "fnc adds(Box b): susp fnc(int) => int { return make(b.n); } "
                    + "# val b = new Box(5); val f = adds(b); return await f(1);",
            // A suspending function may take and return any function.
            "susp fnc twice((fnc(int) => int) f): int { sleep(1); return f(f(1)); } # return await twice(quick);",
            "susp fnc both<T: Sendable>((susp fnc(T) => T) f, T v): T { return await f(v); } # return await both<int>(slow, 1);",
    })
    void accepted(String declarations, String body) {
        String code = program(declarations == null ? "" : declarations, body);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(code), code);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            // The types do not mix in either direction.
            " # return call(susp |int n| -> n);                        # E_EFFECT",
            " # return call(slow);                                     # may wait",
            " # return await run(|int n| -> n);                        # E_EFFECT",
            " # return await run(quick);                               # E_EFFECT",
            " # return await run(susp |int n| -> true);                # lambda",
            " # return await run(susp |int a, int b| -> a);            # arity",
            " # val susp int x = 1; return x;                          # belongs to a function type",
            // Only a caller that can wait may call one.
            "fnc bad((susp fnc(int) => int) f): int { return f(1); } # return 0; # E_SUSP_REQUIRED",
            " # val f = slow; val g = |int n| : int -> f(n); return g(1);  # E_SUSP_REQUIRED",
            // It belongs to one owner, in one task.
            "fnc keep(rebind (susp fnc(int) => int) f): susp fnc(int) => int { return f; } "
                    + "# val f = slow; val g = keep(f); return await g(1);            # take!",
            "fnc keep(rebind (susp fnc(int) => int) f): susp fnc(int) => int { return f; } "
                    + "# val f = slow; val g = keep(take! f); return await f(1);      # moved",
            " # val b = new Box(1); val f = susp || : int -> b.get(); return b.get() + await f(); # moved",
            " # val f = susp |int n| -> await slow(n); val t = task { return await f(1); }; return await t; # E_TASK_CAPTURE",
            // What a lambda keeps has to be given to the function that makes it.
            "fnc bad(Box b): fnc() => int { return || : int -> b.get(); } # return 0; # cannot capture borrowed",
            "fnc bad(mut Box b): fnc() => int { return || : int -> b.get(); } # return 0; # cannot capture borrowed",
            // What waits may go on in another thread, so a value of a type parameter has to be Sendable.
            "susp fnc bad<T>((susp fnc(T) => T) f, T v): int { return 0; } # return 0; # unresolved generics",
            "fnc bad<T>(): susp fnc(T) => T { return susp |T v| : T -> v; } # return 0; # declare <T: Sendable>",
            "pub define class Cell<T> as pub susp fnc same(rebind T v): T { return v; } end "
                    + "# val c = new Cell<Mutex<int>>(); val m = await c.same(new Mutex<int>(1)); return 0; # E_GENERIC_BOUND",
            "pub define class Cell as pub susp fnc same<T>(rebind T v): T { return v; } end "
                    + "# val c = new Cell(); val m = await c.same<Mutex<int>>(new Mutex<int>(1)); return 0; # E_GENERIC_BOUND",
            // What a waiting function only borrows cannot be kept, given to a task, returned or changed.
            "susp fnc bad((fnc(int) => int) f): fnc(int) => int { sleep(1); return f; } # return 0; # cannot return an incoming loan",
            "susp fnc bad((fnc(int) => int) f): int { val t = task<int> { return f(1); }; return await t; } # return 0; # cannot capture borrowed",
            "susp fnc bad(Array<int> all): int { val t = task<int> { return all.size; }; return await t; } # return 0; # cannot capture borrowed",
            "define pub class Leaf as pub val int n; end susp fnc bad(Option<Leaf> o): Leaf { match take! o over on Some(b) -> { sleep(1); return b; } on None -> { return new Leaf(0); } end } "
                    + "# val Option<Leaf> o = Some(new Leaf(1)); val a = await bad(o); val b = await bad(o); return a.n + b.n; # moved",
            "define pub class Leaf as pub val int n; end susp fnc bad(Option<Leaf> o): int { match o over on Some(b) -> { val t = task<int> { return b.n; }; return await t; } on None -> { return 0; } end } "
                    + "# return 0; # cannot capture borrowed",
            // `get` copies an element, so an array of elements that have an owner is given away.
            "susp fnc first<T: Sendable>(Array<T> all): T { sleep(1); return all.get(0); } "
                    + "# val Array<Array<int>> a = [[1, 2]]; val b = await first(a); val c = await first(a); return b.size + c.size; # moved",
            "susp fnc bad(Array<int> all): int { all.add(3); sleep(1); return all.size; } # return 0; # read-only binding",
            // An array that the function returns is given to it, and so is one in a call that starts later.
            "susp fnc same(Array<int> all): Array<int> { sleep(1); return all; } "
                    + "# val Array<int> all = [1]; val b = await same(all); return all.size;  # moved",
            "susp fnc total(Array<int> all): int { sleep(1); return all.size; } "
                    + "# let mut Array<int> all = [1]; val t = task<int> { return await total(all); }; all.add(3); return await t; # moved",
            // A borrow that can write does not cross a wait.
            " # let mut Box b = new Box(1); await b.grow_later(); return b.get(); # E_LOAN_SUSPEND",
    })
    void refused(String declarations, String body, String reason) {
        String code = program(declarations == null ? "" : declarations, body);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(code), code);
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }
}
