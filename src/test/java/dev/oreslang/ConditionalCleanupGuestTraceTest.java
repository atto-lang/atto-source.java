package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Real guest defer traces across conditional calls; not physical ownership reclamation. */
@Timeout(30)
final class ConditionalCleanupGuestTraceTest {
    private static final String HELPERS = """
            fnc predicate(bool value): bool {
                stdio.stdout.write("P");
                return value;
            }
            fnc inner(int value): int {
                defer stdio.stdout.write("i1");
                defer stdio.stdout.write("i2");
                stdio.stdout.write(value);
                return value;
            }
            fnc arm(int value): int {
                defer stdio.stdout.write("a1");
                defer stdio.stdout.write("a2");
                return inner(value);
            }
            """;

    private static String[] forms(String p, String a, String b) {
        return new String[]{
                "val int v = if " + p + " then " + a + " else " + b + " fi; stdio.stdout.write(\"J\"); return v + 100;",
                "val int v = " + p + " ? " + a + " : " + b + "; stdio.stdout.write(\"J\"); return v + 100;",
                "val int v = " + p + " ? { return " + a + "; } : { return " + b + "; }; stdio.stdout.write(\"J\"); return v + 100;",
                "do if " + p + " then return " + a + "; else return " + b + "; fi",
                "if " + p + " do return " + a + "; else return " + b + "; fi",
                "if " + p + " { return " + a + "; } else { return " + b + "; }"
        };
    }

    private static void run(String source, int expected, String trace) throws Exception {
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String name = "conditional-cleanup-trace.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, checked);
             Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                     .out(out).build()) {
            var value = context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
            assertTrue(value.fitsInInt(), source);
            assertEquals(expected, value.asInt(), source);
        }
        assertEquals(trace, out.toString(StandardCharsets.UTF_8), source);
    }

    @Test void rejectEffectfulValuesAndKeepImperativeLifoCleanup() throws Exception {
        int count = 0;
        for (boolean p : new boolean[]{true, false}) {
            String[] bodies = forms("predicate(" + p + ")", "arm(7)", "arm(9)");
            for (int i = 0; i < bodies.length; i++) {
                boolean expression = i < 3;
                int selected = p ? 7 : 9;
                String source = HELPERS + "pub fnc main(): int { defer stdio.stdout.write(\"M\"); "
                        + bodies[i] + " }";
                if (expression) {
                    var error = assertThrows(IllegalArgumentException.class,
                            () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
                    assertTrue(error.getMessage().contains("E_IF_EFFECT"), error::getMessage);
                } else run(source, selected, "P" + selected + "i2i1a2a1M");
                count++;
            }
        }
        assertEquals(12, count);
    }

    @Test void missingImperativeElseFallsThroughWithoutRegisteringInactiveDefers() throws Exception {
        for (String body : new String[]{
                "do if predicate(false) then return arm(7); fi",
                "if predicate(false) do return arm(7); fi",
                "if predicate(false) { return arm(7); }"
        }) {
            run(HELPERS + "pub fnc main(): int { defer stdio.stdout.write(\"M\"); "
                    + body + " stdio.stdout.write(\"J\"); return 42; }", 42, "PJM");
        }
    }

    @Test void repeatedSelectedCallsRetireEachActivationBeforeTheNext() throws Exception {
        for (boolean p : new boolean[]{true, false}) {
            int first = p ? 7 : 9;
            int second = p ? 9 : 7;
            String source = HELPERS + """
                    pub fnc main(): int {
                        defer stdio.stdout.write("M");
                        let int a = 0;
                        if predicate(%s) do set a <- arm(7); else set a <- arm(9); fi
                        stdio.stdout.write("J");
                        let int b = 0;
                        if predicate(%s) do set b <- arm(9); else set b <- arm(7); fi
                        stdio.stdout.write("K");
                        return a * 10 + b;
                    }
                    """.formatted(p, p);
            run(source, first * 10 + second,
                    "P" + first + "i2i1a2a1J" + "P" + second + "i2i1a2a1KM");
        }
    }
}
