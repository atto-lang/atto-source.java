package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Actual strict-source JVM guest trace; not a native AOT or cleanup proof. */
final class ConditionalEffectGuestTraceTest {
    private static final String HELPERS = """
            fnc predicate(bool value): bool {
                stdio.stdout.write("P");
                return value;
            }
            fnc selected(int value): int {
                stdio.stdout.write(value);
                return value;
            }
            """;

    private static void assertTrace(String body, boolean p, boolean expression) throws Exception {
        String source = HELPERS + "pub fnc main(): int { " + body + " }";
        if (expression) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
            assertTrue(error.getMessage().contains("E_IF_EFFECT"), error::getMessage);
            return;
        }
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String name = "conditional-effect-trace.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, checked);
             Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                     .out(out).build()) {
            var value = context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
            assertTrue(value.fitsInInt(), source);
            assertEquals(p ? 7 : 9, value.asInt(), source);
        }
        assertEquals(p ? "P7" : "P9", out.toString(StandardCharsets.UTF_8), source);
    }

    @Test void rejectEffectfulValueIf() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("val int v = if predicate(" + p
                    + ") then selected(7) else selected(9) fi; return v + 100;", p, true);
    }
    @Test void rejectEffectfulTernary() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("val int v = predicate(" + p
                    + ") ? selected(7) : selected(9); return v + 100;", p, true);
    }
    @Test void rejectEffectfulBracedTernary() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("val int v = predicate(" + p
                    + ") ? { return selected(7); } : { return selected(9); }; return v + 100;", p, true);
    }
    @Test void prefixDoIfTrace() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("do if predicate(" + p
                    + ") then return selected(7); else return selected(9); fi", p, false);
    }
    @Test void suffixIfDoTrace() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("if predicate(" + p
                    + ") do return selected(7); else return selected(9); fi", p, false);
    }
    @Test void bracedStatementIfTrace() throws Exception {
        for (boolean p : new boolean[]{true, false})
            assertTrace("if predicate(" + p
                    + ") { return selected(7); } else { return selected(9); }", p, false);
    }

    @Test void deadArmsMustStillTypeCheck() {
        for (String body : new String[]{
                "return if true then 7 else false fi;",
                "return if false then false else 7 fi;",
                "return true ? 7 : false;",
                "return false ? false : 7;",
                "return true ? { return 7; } : { return false; };",
                "do if true then return 7; else return false; fi",
                "if true do return 7; else return false; fi",
                "if true { return 7; } else { return false; }"
        }) {
            String source = "pub fnc main(): int { " + body + " }";
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source), source);
        }
    }
}
