package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code T: Sendable} lets generic code hand a T to a task. The body may rely
 * on it only because every call proves the concrete type safe to move.
 */
final class SendableBoundTest {
    private static final String LIBRARY = """
            fnc later<T: Sendable>(T value): Future<T> { return task { return value; }; }
            fnc outcome<T: Sendable>(Future<T> work): Future<Result<T, Error>> {
              return task { return trap await work; };
            }
            fnc eight(): Future<int> { return task { return 8; }; }
            fnc fails(): Future<int> { return task { throw new Error("boom"); return 1; }; }
            define class Holder<T> as
              pub T item;
              constructor(T item) { self.item = item; }
            end
            define class Pair<A, B> as
              pub A a;
              pub B b;
              constructor(A a, B b) { self.a = a; self.b = b; }
            end
            define class Chain<T> as
              pub Option<Chain<T>> next;
              constructor(Option<Chain<T>> next) { self.next = next; }
            end
            define class Widening<T> as
              pub Option<Widening<Mutex<T>>> next;
              constructor(Option<Widening<Mutex<T>>> next) { self.next = next; }
            end
            define class Guarded as
              pub Mutex<int> cell;
              constructor(Mutex<int> cell) { self.cell = cell; }
            end
            """;

    private static int eval(String source) throws Exception {
        try (Context context = Context.newBuilder("ores").out(new ByteArrayOutputStream())
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "sendable.atto").build()).asInt();
        }
    }

    private static int run(String declarations, String body) throws Exception {
        return eval(LIBRARY + declarations + "\npub async fnc main(): int { " + body + " }");
    }

    private static void refused(String code, String declarations, String body) {
        String message = assertThrows(PolyglotException.class, () -> run(declarations, body)).getMessage();
        assertTrue(message.contains(code), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return await later(42);",
            "const s = await later(\"hi\"); return s.length + 40;",
            "const Holder<int> h = await later(new Holder<int>(42)); return h.item;",
            "const r = await outcome(eight()); return r.unwrap() + 34;",
            "const r = await outcome(fails()); if (r.is_err()) then return 42; fi return 0;",
    })
    void aBoundedGenericMayCrossATask(String body) throws Exception {
        assertEquals(42, run("", body));
    }

    @Test
    void containersOfABoundedGenericAreSendable() throws Exception {
        assertEquals(3, run("fnc all<T: Sendable>(List<T> xs): Future<List<T>> { return task { return xs; }; }",
                "const ys = await all([1, 2, 3]); return ys.length;"));
    }

    @Test
    void aBoundIsForwardedToAnotherBoundedCall() throws Exception {
        assertEquals(42, run("fnc relay<U: Sendable>(U value): Future<U> { return later(value); }",
                "return await relay(42);"));
    }

    @Test
    void aSuspendingFunctionTakesOnlyBoundedGenericValues() throws Exception {
        assertEquals(42, run("async fnc same<T: Sendable>(T value): T { return value; }", "return await same(42);"));
        refused("concrete owned task-safe data",
                "async fnc first<A: Sendable, B>(A a, B b): A { return a; }", "return await first(1, 2);");
    }

    /** The class's own A and B must not be confused with the function's. */
    @Test
    void swappedParameterNamesResolveInTheirOwnScopes() throws Exception {
        assertEquals(42, run(
                "fnc swap<A: Sendable, B: Sendable>(Pair<B, A> p): Future<Pair<B, A>> { return task { return p; }; }",
                "const p = await swap(new Pair<int, string>(42, \"x\")); return p.a;"));
        refused("CPU task result",
                "fnc swap<A: Sendable, B>(Pair<B, A> p): Future<Pair<B, A>> { return task { return p; }; }",
                "return 0;");
    }

    @Test
    void aBoundAllowsADefaultType() throws Exception {
        assertEquals(42, run("fnc keep<T: Sendable = int>(T value): Future<T> { return task { return value; }; }",
                "return await keep(42);"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "const f = eight(); const x = await later(take! f); return 0;",
            "const f = |int x| -> x + 1; const x = await later(f); return 0;",
            "const m = new Mutex<int>(1); const x = await later(m); return 0;",
            "const m = new Mutex<int>(1); const x = await later<Mutex<int>>(m); return 0;",
    })
    void everyCallProvesTheConcreteType(String body) {
        refused("E_GENERIC_BOUND", "", body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Guarded", "Holder<Mutex<int>>", "Pair<int, Mutex<int>>", "Widening<int>"})
    void aClassIsCheckedThroughItsFields(String type) {
        refused("E_GENERIC_BOUND", "fnc go(" + type + " h): void { const f = later(take! h); return; }",
                "return 0;");
    }

    @Test
    void anOrdinaryRecursiveClassIsSendable() throws Exception {
        assertEquals(42, run("fnc go(Chain<int> h): void { const f = later(take! h); return; }", "return 42;"));
    }

    @Test
    void anUnboundedGenericStillCannotCross() {
        refused("CPU task result", "fnc raw<T>(T value): Future<T> { return task { return value; }; }",
                "return await raw(1);");
        refused("E_GENERIC_BOUND", "fnc relay<U>(U value): Future<U> { return later(value); }",
                "return await relay(1);");
    }

    /** The bound belongs to its own function, and says nothing about wrappers or copies. */
    @Test
    void theBoundGrantsNothingElse() {
        refused("CPU task result", """
                define class Maker as
                  constructor() { }
                  make<T>(T value): Future<T> { return task { return value; }; }
                end""", "return 0;");
        refused("E_TASK_CAPTURE",
                "fnc hold<T: Sendable>(Mutex<T> m): Future<int> { return task { const k = m; return 1; }; }",
                "return 0;");
        refused("E_MOVED",
                "susp fnc both<T: Sendable>(T value): T { val f = task { return value; }; return value; }", "return 0;");
    }

    @Test
    void guestCodeCannotRedefineSendable() {
        assertThrows(PolyglotException.class, () -> eval("""
                define interface Sendable as
                end
                pub fnc main(): int { return 0; }"""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "fnc same<T: Ord>(T a): T { return a; } | the bounds are Sendable and Eq",
            "define class Box<T: Sendable> as pub T item; end | only on fnc declarations",
            "define interface Box<T: Sendable> as end | only on fnc declarations",
    })
    void otherBoundsAreRefusedByName(String declaration, String expected) {
        String message = assertThrows(RuntimeException.class, () -> Parser.parse(declaration)).getMessage();
        assertTrue(message.contains("E_GENERIC_BOUND") && message.contains(expected), message);
    }

    @Test
    void theParserKeepsTheBound() {
        Ast.FunctionDecl fn = (Ast.FunctionDecl) Parser.parse(
                "fnc pick<A, B: Sendable, C: Sendable = int>(A a, B b, C c): B { return b; }")
                .modules().getFirst().declarations().getFirst();
        assertEquals(List.of("A", "B", "C"), fn.genericParameters());
        assertEquals(java.util.Set.of("B", "C"), Ast.GenericParameter.sendableNames(fn.genericSpecs()));
    }

    /** Not about the bound: a nested call's declared result also fixes T. */
    @Test
    void aNestedCallFixesAGenericParameter() throws Exception {
        assertEquals(8, run("fnc pass<T>(Future<T> f): Future<T> { return f; }", "return await pass(eight());"));
        assertEquals(16, run("fnc every<T>(List<Future<T>> fs): Future<List<T>> { return Future.all(fs); }",
                "const xs = await every([eight(), eight()]); return xs[0] + xs[1];"));
    }
}
