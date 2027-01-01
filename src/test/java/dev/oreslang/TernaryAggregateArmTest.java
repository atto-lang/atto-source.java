package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class TernaryAggregateArmTest {
    private static void parse(String expression) {
        Parser.parseStrictAtto("fnc f(bool c): void { val v = " + expression + "; return; }");
    }

    @Test void explicitAggregateAndSingleResultArmsParse() {
        for (String expr : new String[]{
                "c ? struct{status: 42} : struct{status: 7}",
                "c ? Record.of(status: 42) : Record.of(status: 7)",
                "c ? struct{} : struct{}",
                "c ? Record.of() : Record.of()",
                "c ? { return struct{status: 42}; } : struct{status: 7}",
                "c ? Record.of(status: 7) : { ^ Record.of(status: 42); }",
                "c ? Record.of(status: false ? 7 : 42) : Record.of(status: 0)",
                "c ? struct{status: int}{status: 42} : struct{status: int}{status: 7}",
                "c ? { return 42; } : { ^ 7; }"}) {
            assertDoesNotThrow(() -> parse(expr), expr);
        }
    }

    @Test void bareBracesNeverBecomeAggregatesOrImplicitTailBlocks() {
        for (String expr : new String[]{
                "c ? {} : {}",
                "c ? 42 : {}",
                "c ? {status: 42} : Record.of(status: 7)",
                "c ? Record.of(status: 7) : {status: 42}",
                "c ? {42} : 7",
                "c ? { val x = 42; return x; } : 7"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
            assertTrue(error.getMessage().contains("E_VALUE_ARM"), error::getMessage);
        }
    }

    @Test void optionAndResultConstructorsArePureArms() {
        String f = "fnc f(bool c, int n): Result<int, String> { return c ? Ok(%s) : Err(\"no\"); }";
        assertDoesNotThrow(() -> Parser.parseStrictAtto(f.formatted("n")));
        assertDoesNotThrow(() -> Parser.parseStrictAtto("fnc f(bool c): Option<int> { return c ? Some(1) : None; }"));
        for (String program : new String[]{
                // An argument with an effect, and a function of the program with the same name.
                f.formatted("noisy()") + " fnc noisy(): int { stdio.println(1); return 1; }",
                f.formatted("n") + " fnc Ok(int n): Result<int, String> { stdio.println(n); return Err(\"own\"); }"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(program), program);
            assertTrue(error.getMessage().contains("E_IF_EFFECT"), error::getMessage);
        }
    }

    @Test void legacyExplicitStructSyntaxStillParses() {
        assertDoesNotThrow(() -> Parser.parse("fnc f(): void { val x = struct{status: int}{status: 42}; return; }"));
        assertDoesNotThrow(() -> Parser.parse("fnc f(): void { val x = infer struct{status: 42}; return; }"));
    }

    @Test void aggregateResultsPreserveFieldsAndSourceOrder() throws Exception {
        String program = """
                fnc first(): int { stdio.stdout.write("A"); return 40; }
                fnc second(): int { stdio.stdout.write("B"); return 2; }
                fnc unexpected(): int { stdio.stdout.write("X"); return 9; }
                pub routine main(): void {
                    val s = true ? struct{x: first(), y: second()} : struct{x: unexpected(), y: unexpected()};
                    const r = false ? Record.of(x: unexpected(), y: unexpected()) : { ^ Record.of(x: first(), y: second()); };
                    stdio.stdout.write(s.x + s.y + r.x + r.y);
                }
                """;
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(program));
        assertTrue(rejected.getMessage().contains("E_IF_EFFECT"), rejected::getMessage);
        String clean = """
                pub routine main(): void {
                    val s = true ? struct{x: 40, y: 2} : struct{x: 9, y: 9};
                    const r = false ? Record.of(x: 9, y: 9) : { ^ Record.of(x: 40, y: 2); };
                    stdio.stdout.write(s.x);
                    stdio.stdout.write(s.y);
                    stdio.stdout.write(r.x);
                    stdio.stdout.write(r.y);
                    stdio.stdout.write(s.x + s.y + r.x + r.y);
                }
                """;
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(clean);
        var out = new ByteArrayOutputStream();
        String name = "ternary-aggregate-result.ores";
        try (var lease = OresLanguage.openPrecheckedProgram(name, clean, checked);
             Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, clean, name).build());
        }
        assertEquals("40240284", out.toString(StandardCharsets.UTF_8));
    }

    @Test void armReturnDoesNotReturnFromFunctionAndOnlySelectedArmExecutes() throws Exception {
        String program = """
                fnc yes(): int { stdio.stdout.write("Y"); return 40; }
                fnc no(): int { stdio.stdout.write("N"); return 5; }
                pub routine main(): void {
                    val int x = true ? { return yes(); } : { ^ no(); };
                    val int y = false ? { return yes(); } : { ^ no(); };
                    stdio.stdout.write(x + y + 1);
                }
                """;
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(program));
        assertTrue(rejected.getMessage().contains("E_IF_EFFECT"), rejected::getMessage);
        String clean = """
                pure fnc yes(): int { return 40; }
                pure fnc no(): int { return 5; }
                pub routine main(): void {
                    val int x = true ? { return yes(); } : { ^ no(); };
                    val int y = false ? { return yes(); } : { ^ no(); };
                    stdio.stdout.write(x + y + 1);
                }
                """;
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(clean);
        var out = new ByteArrayOutputStream();
        String name = "ternary-aggregate-arm.ores";
        try (var lease = OresLanguage.openPrecheckedProgram(name, clean, checked);
             Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, clean, name).build());
        }
        assertEquals("46", out.toString(StandardCharsets.UTF_8));
    }
}
