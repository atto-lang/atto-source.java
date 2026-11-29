package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class ScalarColonSwitchTest {
    private static String wrap(String cases) {
        return "fnc choose(int v): int { do switch v over " + cases + " end; return 99; }";
    }

    @Test void colonAndArrowHaveIdenticalStatementAst() {
        var colon = Parser.parseStrictAtto(wrap("case 7, 8: return 42; default: return 0;"));
        var arrow = Parser.parseStrictAtto(
                "fnc choose(int v): int { switch |v| over case 7, 8 -> { return 42; } default -> { return 0; } end; return 99; }");
        assertEquals(arrow, colon);
        assertEquals(colon, Parser.parseStrictAtto("fnc choose(int v): int { switch v over { case 7, 8: return 42; default: return 0; } return 99; }"));
    }

    @Test void literalDispatchAndControlFlowExecuteThroughExistingCompiler() throws Exception {
        String source = """
                fnc input(): int { stdio.stdout.write("S"); return 8; }
                fnc choose(int v): int {
                    do switch v over
                        case 7, 8: return 42;
                        case -1: return 17;
                        default: return 23;
                    end;
                    return 99;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(input()));
                    stdio.stdout.write(":");
                    stdio.stdout.write(choose(7));
                    stdio.stdout.write(":");
                    stdio.stdout.write(choose(-1));
                    stdio.stdout.write(":");
                    stdio.stdout.write(choose(5));
                    switch 7 over {
                        case 7: stdio.stdout.write(":A");
                        default: stdio.stdout.write("bad");
                    }
                    stdio.stdout.write(":Z");
                }
                """;
        var program = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String name = "scalar-colon-switch.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
             Context context = Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
        }
        assertEquals("S42:42:17:23:A:Z", out.toString(StandardCharsets.UTF_8));
    }

    @Test void bothCanonicalFormsProveDefiniteReturnWithoutTrailingReturn() throws Exception {
        String source = """
                fnc classify(int v): int {
                    do switch v over
                        case 7, 8: return 42;
                        case -1: return 17;
                        default: return 23;
                    end;
                }
                fnc classify_braced(int v): int {
                    switch v over {
                        case 7, 8: return 42;
                        case -1: return 17;
                        default: return 23;
                    }
                }
                pub routine main(): void {
                    stdio.stdout.write(classify(7));
                    stdio.stdout.write(":");
                    stdio.stdout.write(classify_braced(8));
                    stdio.stdout.write(":");
                    stdio.stdout.write(classify(-1));
                    stdio.stdout.write(":");
                    stdio.stdout.write(classify_braced(5));
                }
                """;
        var program = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String name = "scalar-colon-definite-return.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
             Context context = Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
        }
        assertEquals("42:42:17:23", out.toString(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckStrictAtto(
                    "fnc f(int v): int { do switch v over case 7: return 42; end; }"));
    }

    @Test void orderedPredicatesAndGroupedLabelsExecuteWithEnclosingReturn() throws Exception {
        String source = """
                fnc subject(int v): int { stdio.stdout.write("S"); return v; }
                fnc classify(int v): int {
                    do switch subject(v) over
                        case 7, 8: return 42;
                        case v < 5: return 17;
                        default: return 23;
                    end;
                }
                fnc prior(int v): int {
                    switch v over {
                        case v >= 5: return 42;
                        case 7, 8: return 0;
                        default: return 23;
                    }
                }
                pub routine main(): void {
                    stdio.stdout.write(classify(7));
                    stdio.stdout.write(classify(4));
                    stdio.stdout.write(classify(5));
                    stdio.stdout.write(prior(8));
                }
                """;
        var program = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String name = "scalar-colon-predicate.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
             Context context = Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
        }
        assertEquals("S42S17S2342", out.toString(StandardCharsets.UTF_8));
        for (String bad : new String[] {
            "case 7: return 42; case v < missing: return 0; default: return 0;",
            "case 7: return 42; case v < 5: return true; default: return 0;",
            "case 7: return 42; case v < true: return 0; default: return 0;",
            "case 7: return 42; case v < 5, 8: return 0; default: return 0;"
        }) assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(wrap(bad)), bad);
    }

    @Test void malformedOrUnsupportedLabelsFailClosed() {
        for (String cases : new String[] {
                "case 7, 7: return 42; default: return 0;",
                "case 0: return 42; case -0: return 17; default: return 0;",
                "case 7: return 42; case 7: return 17; default: return 0;",
                "case 7, true: return 42; default: return 0;",
                "case v < 5: return 42; default: return 0;",
                "case 7, v < 5: return 42; default: return 0;",
                "case 7: return 42; default -> { return 0; }",
                "default: return 0; case 7: return 42;",
                "default: return 0; default: return 42;",
                "case 7: default: return 0;"
        }) assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(wrap(cases)), cases);
    }

    @Test void imperativeMarkerAndOuterDelimiterMustAgree() {
        for (String bad : new String[] {
            "fnc f(int v): int { switch v over case 7: return 42; default: return 0; end; }",
            "fnc f(int v): int { do switch v over case 7: return 42; default: return 0; }",
            "fnc f(int v): int { switch v over { case 7: return 42; default: return 0; end; } }"
        }) assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(bad), bad);
    }

    @Test void explicitOverRequiredForColonAndPreservedForArrow() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(
                "fnc f(int v): int { switch v case 7: return 42; default: return 0; end }"));
        assertDoesNotThrow(() -> Parser.parseStrictAtto(
                "fnc f(int v): int { switch v case 7 -> { return 42; } default -> { return 0; } end }"));
        assertDoesNotThrow(() -> Parser.parseStrictAtto(
                "fnc f(int v): int { switch v over case 7 -> { return 42; } default -> { return 0; } end }"));
    }
}
