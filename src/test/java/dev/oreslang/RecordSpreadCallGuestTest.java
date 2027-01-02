package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Record spread in calls (atto-spec language/pair-literals-and-bindings-v3.md). Several programs
 * come from atto-platform-conformance conformance/tuple-record-call-spread-v2.json.
 */
class RecordSpreadCallGuestTest {
    private static final String DECLARATIONS = """
            fnc say(string mark, int n): int { stdio.stdout.write(mark); return n; }
            fnc f(int a, int b): int { return a * 10 + b; }
            fnc three(int a, int b? = 2, int c? = 3): int { return a * 100 + b * 10 + c; }
            fnc arity(int a): int { return 1; }
            fnc arity(int a, int b): int { return 2; }
            fnc none(): int { return 42; }
            fnc pick<T>(T a, int b): T { return a; }
            fnc size(List<int> xs, int b): int { return xs.length * 10 + b; }
            fnc make_record(): record{a: int, b: int} { return {b: 2, a: 4}; }
            fnc forward(record{a: int, b: int} r): int { return f(...r); }
            async fnc wait_for(int n): int { return n; }
            extension mtd (int self) plus(int n, int m): int { return self + n * m; }
            define module Arith as
              pub fnc sub(int a, int b): int { return a - b; }
            end
            define class Plain as
              pub let int first;
              pub let int second;
            end
            define class Duo as
              pub let int first;
              pub let int second;
              constructor(int first, int second? = 9) { self.first = first; self.second = second; }
              pub mtd mix(int a, int b): int { return self.first * 100 + a * 10 + b; }
              pub mtd own(): int { const r = {b: 1, a: 2}; return mix(...r) + self.mix(...r); }
              pub static fnc sub(int a, int b): int { return a - b; }
            end
            """;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private long run(String body) throws Exception {
        return program("pub fnc main(): int { " + body + " }");
    }

    private long program(String main) throws Exception {
        String source = DECLARATIONS + main;
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
        try (Context context = Context.newBuilder("ores").out(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "spread.ores").build()).asLong();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "f(...r)                              | 42",
            "f(...{b: 2, a: 4})                   | 42",
            "f(...record{b: 2, a: 4})             | 42",
            "f(4, ...{b: 2})                      | 42",
            "f(...{b: 2}, ...{a: 4})              | 42",
            "f(a = 4, ...(), b = 2)               | 42",
            "f(a: 4, ...{b: 2})                   | 42",
            "f(...outer.inner)                    | 42",
            "forward(r)                           | 42",
            "three(...{a: 1})                     | 123",
            "three(c: 9, ...{a: 1})               | 129",
            "three(...(4, 5), ...{c: 6})          | 456",
            "three(...pair, c: 1)                 | 781",
            "arity(...{a: 1})                     | 1",
            "arity(...{b: 1, a: 1})               | 2",
            "none(...record{})                    | 42",
            "pick<int>(...r)                      | 4",
            "pick(...{b: 1, a: 7})                | 7",
            "size(...{b: 2, xs: [1, 2, 3, 4]})    | 42",
            "Arith.sub(...r)                      | 2",
            "1.plus(...{m: 3, n: 2})              | 7",
            "new Duo(1).mix(...r)                 | 142",
            "new Duo(1).own()                     | 242",
            "Duo.sub(...r)                        | 2",
            "new Duo(...{first: 3}).second        | 9",
            "new Duo(...{second: 4, first: 3}).second | 4",
            "new Plain(...{second: 4, first: 3}).first | 3"})
    void aRecordSpreadsByFieldName(String call, long expected) throws Exception {
        assertEquals(expected, run("const r = {b: 2, a: 4}; const outer = {inner: {b: 2, a: 4}}; "
                + "const pair = (7, 8); return " + call + ";"));
    }

    @Test
    void fieldValuesRunOnceInWrittenOrder() throws Exception {
        assertEquals(123, run("return three(say(\"x\", 1), ...{c: say(\"c\", 3), b: say(\"b\", 2)});"));
        assertEquals("xcb", out.toString());
    }

    @Test
    void aFieldValueMayAwait() throws Exception {
        assertEquals(42, program("pub async fnc main(): int { return f(...{b: await wait_for(2), a: 4}); }"));
    }

    @Test
    void aReturnedRecordIsSpreadThroughALocal() throws Exception {
        assertEquals(42, run("const r = make_record(); return f(...r);"));
    }

    @Test
    void aRecordThatOwnsAListIsMovedAsByPosition() throws Exception {
        assertEquals(42, run("const r = {b: 2, xs: [1, 2, 3, 4]}; return size(...r);"));
        assertEquals(42, program("fnc first(List<int> a, int z): int { return a.length * 10 + z; } "
                + "pub fnc main(): int { const r = {z: 2, a: [1, 2, 3, 4]}; return first(...r); }"));
        for (String call : new String[]{"size(...r)", "size(r.xs, r.b)"}) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> run("const r = {b: 2, xs: [1, 2, 3, 4]}; return " + call + " + r.b;"));
            assertTrue(error.getMessage().contains("E_MOVED"), error.getMessage());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "f(...{z: 4, b: 2})          | unknown named argument 'z'",
            "f(...{a: 4}, a = 2, b = 2)  | duplicate named argument 'a'",
            "f(...{a: 4}, ...{a: 2})     | duplicate named argument 'a'",
            "f(4, ...{a: 2, b: 2})       | takes 2 argument(s)",
            "three(4, ...{a: 2, b: 2})   | duplicate",
            "f(...{a: 4})                | takes 2 argument(s), got 1",
            "f(...{a: 4}, 2)             | positional arguments cannot follow named arguments",
            "f(a = 4, ...(2, 3))         | positional arguments cannot follow named arguments",
            "three(...{a: omit})         | unknown name 'omit'",
            "f(...make_record())         | write 'const r = ...;' first",
            "f(...(infer struct{a: 4, b: 2})) | spread requires a statically known tuple or fixed array",
            "f(...[1, 2].length)         | spread requires a statically known tuple or fixed array"})
    void aSpreadThatDoesNotFitIsRefused(String call, String message) {
        String source = DECLARATIONS + "pub fnc main(): int { return " + call + "; }";
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    @Test
    void aFunctionValueHasNoParameterNames() {
        var error = assertThrows(IllegalArgumentException.class, () -> run("const g = f; return g(...{a: 1, b: 2});"));
        assertTrue(error.getMessage().contains("NAMED_CALL_BINDING_UNSUPPORTED"), error.getMessage());
    }
}
