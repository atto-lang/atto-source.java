package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Default values and left-out arguments (atto-spec chapter 27). */
class DefaultArgumentGuestTest {
    private static final String DECLARATIONS = """
            fnc say(string mark, int n): int { stdio.stdout.write(mark); return n; }
            fnc combine(int a? = 10, int b, int? c?): int { return a * 100 + b * 10 + c.unwrap_or(7); }
            fnc later_name(a: int, b?: int = 2, c?: int ??= 3, d?: int? ??= Some(4)): int {
              return a * 1000 + b * 100 + c * 10 + d.unwrap_or(0);
            }
            fnc exact(int a): int { return 1; }
            fnc exact(int a, int b? = 2, int c? = 3): int { return 2; }
            fnc pick<T>(T a, T? b?, int n? = 2): int { return n; }
            fnc apply((int) => int f, int n? = 4): int { return f(n); }
            fnc down(int n? = 3): int { return n <= 0 ? 0 : 1 + down(n - 1); }
            async fnc wait_for(int a, int b? = 2): int { return a + b; }
            extension mtd (int self) plus_or(int n? = 5): int { return self + n; }
            define module Arith as
              pub fnc sub(int a, int b? = 1): int { return a - b; }
            end
            define interface Mixer as
              mtd mix(int a, int b? = 5): int;
            end
            define class Duo implements Mixer as
              pub let int first;
              pub let int second;
              constructor(int first, int second? = 9) { self.first = first; self.second = second; }
              pub mtd mix(int a, int b? = 3): int { return self.first * 100 + a * 10 + b; }
              pub mtd twice(): int { return self.mix(1) + mix(1); }
              pub static fnc sub(int a? = 50, int b): int { return a - b; }
            end
            define class Cell<T> as
              pub let int tag;
              constructor(T held, int tag? = 6) { self.tag = tag; }
            end
            fnc use(Mixer m): int { return m.mix(1); }
            """;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private long run(String body) throws Exception {
        return program(DECLARATIONS + "pub fnc main(): int { " + body + " }");
    }

    private long program(String source) throws Exception {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
        try (Context context = Context.newBuilder("ores").out(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "defaults.ores").build()).asLong();
        }
    }

    private static void refused(String message, String source) {
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static void refusedCall(String message, String call) {
        refused(message, DECLARATIONS + "pub fnc main(): int { return " + call + "; }");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "combine(b: 2)                  | 1027",
            "combine(omit, 2)               | 1027",
            "combine(_, 2, None)            | 1027",
            "combine(a: _, b: 2, c: Some(1)) | 1021",
            "combine(8, 2)                  | 827",
            "combine(c: Some(1), b: 2, a: 8) | 821",
            "later_name(1)                  | 1234",
            "later_name(1, d: None)         | 1230",
            "later_name(...(1, 5))          | 1534",
            "exact(1)                       | 1",
            "exact(1, 2)                    | 2",
            "pick(\"x\")                    | 2",
            "pick<string>(\"x\", n: 8)      | 8",
            "down()                         | 3",
            "1.plus_or() * 100 + 1.plus_or(2) | 603",
            "Arith.sub(9)                   | 8",
            "pkg::exact(5)                  | 1",
            "new Duo(1).second             | 9",
            "new Duo(second: 4, first: 2).second | 4",
            "new Cell<int>(1).tag           | 6",
            "new Cell<>(1).tag              | 6",
            "new Duo(1).mix(2)             | 123",
            "new Duo(1).mix(b: 1, a: 2)    | 121",
            "new Duo(1).twice()            | 226",
            "Duo.sub(b: 8)                 | 42",
            "down(down(down()))             | 3",
            "true ? down() : down(1)        | 3"})
    void leftOutArgumentsGetTheirDefaults(String call, long expected) throws Exception {
        assertEquals(expected, run("return " + call + ";"));
    }

    @Test
    void aLambdaCanStandBeforeALeftOutArgument() throws Exception {
        assertEquals(8, run("return apply(|int x| -> x * 2);"));
    }

    @Test
    void aCallThroughAnInterfaceUsesTheDefaultOfTheInterface() throws Exception {
        assertEquals(115, run("const p = new Duo(1); return use(p);"));
    }

    @Test
    void anAsyncFunctionCanHaveDefaults() throws Exception {
        assertEquals(3, program(DECLARATIONS + "pub async fnc main(): int { return await wait_for(1); }"));
    }

    @Test
    void bareCallsUseOnlyOmittedDefaults() throws Exception {
        assertEquals(42, program("""
                fnc read(string host? = "api", bool enabled? = true, int port): int {
                    if (host eq "api" && enabled) { return port; }
                    return 0;
                }
                pub fnc main(): int {
                    const int port=42;
                    const off=read enabled: false port=port;
                    return off + (read port: port);
                }
                """));
        assertEquals(3, program(DECLARATIONS + "pub async fnc main(): int { return await (wait_for a: 1); }"));
    }

    @Test
    void writtenArgumentsRunOnceInWrittenOrder() throws Exception {
        assertEquals(1051, run("return combine(c: Some(say(\"c\", 1)), b: say(\"b\", 5));"));
        assertEquals("cb", out.toString());
    }

    @Test
    void everyKindOfConstantCanBeADefault() throws Exception {
        assertEquals(1, program("""
                fnc same(string s? = "x", bool b? = true, float r? = 1.5, int n? = -3, i32 w? = 7, int? o? = Some(-4)): bool {
                  return s eq "x" && b && r eq 1.5 && n eq -3 && w eq 7 && o.unwrap_or(0) eq -4;
                }
                pub fnc main(): int { return same() && !same("y") && !same(n: 2) ? 1 : 0; }
                """));
    }

    @Test
    void aValueNamedOmitIsAnOrdinaryArgument() throws Exception {
        assertEquals(727, run("const int omit = 7; return combine(omit, 2);"));
    }

    @Test
    void aCallMustFitOneDeclaration() {
        refusedCall("missing required argument 'b'", "combine(2)");
        refusedCall("cannot leave out required parameter 'b'", "combine(omit, omit)");
        refusedCall("unknown named argument 'z'", "combine(b: 1, z: 2)");
        refusedCall("duplicate", "combine(1, 2, a: 3)");
        refusedCall("expected Named[name=Option", "combine(b: 2, c: 5)");
        refusedCall("unknown name 'omit'", "down(say(\"\", omit))");
        refusedCall("missing required argument 'first'", "new Duo().second");
        refused("E_AMBIGUOUS_OVERLOAD", """
                fnc f(int a, int b? = 2): int { return 1; }
                fnc f(int a, int b? = 2, int c? = 3): int { return 2; }
                pub fnc main(): int { return f(1); }
                """);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "int x = 3              | a default needs '?' after the parameter name",
            "x: int = 3             | a default needs '?' after the parameter name",
            "int x?                 | needs a default value",
            "x?: int                | needs a default value",
            "x: int??               | only one postfix '?'",
            "int x? = other()       | E_DEFAULT_NOT_CONSTANT",
            "int x? = 1 + 2         | expected",
            "int x? = \"a\"         | default of parameter 'x'",
            "int? x? = 3            | default of parameter 'x'",
            "int? x? ?= 3           | E_UNSUPPORTED",
            "borrow Cell x? = None  | E_UNSUPPORTED"})
    void aBadDefaultIsRefusedWithoutAnyCall(String parameter, String message) {
        refused(message, "define class Cell as pub let int v; end fnc other(): int { return 1; } fnc f("
                + parameter + "): int { return 1; } pub fnc main(): int { return 0; }");
    }

    @Test
    void strictWidthsApplyToDefaults() {
        String source = "fnc f(i8 x? = %s): int { return 1; } pub fnc main(): int { return f(); }";
        TypeChecker.checkTypesWithDiagnostics(Parser.parse(source.formatted("-128")), true);
        var error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.checkTypesWithDiagnostics(Parser.parse(source.formatted("500")), true));
        assertTrue(error.getMessage().contains("ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE"), error.getMessage());
    }

    @Test
    void aFunctionValueNeedsEveryArgument() throws Exception {
        assertEquals(6, run("const f = |int a| -> Arith.sub(a, b: 3); return f(9);"));
        assertThrows(IllegalArgumentException.class, () -> run("const g = down; return g();"));
        refused("expected", "pub fnc main(): int { const f = |int x? = 3| -> x; return f(1); }");
    }

    @Test
    void importedDeclarationsKeepTheirDefaults(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("lib.atto"), """
                pub fnc sub(int a, int b? = 1): int { return a - b; }
                pub define class Duo as
                  pub let int second;
                  pub constructor(int first, int second? = 9) { self.second = second; }
                  pub mtd add(int a, int b? = 3): int { return a + b; }
                end
                """);
        Path main = Files.writeString(directory.resolve("main.atto"), """
                import fnc sub from "./lib.atto";
                import class Duo from "./lib.atto";
                pub fnc main(): int {
                  const p = new Duo(1);
                  stdio.stdout.write(sub(5) * 1000 + imports::sub(8) * 100 + p.second * 10 + p.add(1));
                  return 0;
                }
                """);
        LinkedProgramRunner.validate(main);
        LinkedProgramRunner.runWithExitStatus(main, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals("4794", out.toString());
    }
}
