package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, unit = TimeUnit.MINUTES)
final class SharedNestedRecoveryV3Test {
    private static long run(String source, String label) throws Exception {
        // The ordinary Polyglot path selects checked i64 from the .atto
        // filename but still uses the compatibility grammar. Explicitly
        // exercise the existing strict frontend and trusted checked-AST
        // lease; do not rewrite the source or silently fall back.
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        String unit = label + ".atto";
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build();
             var lease = OresLanguage.openPrecheckedProgram(unit, source, checked)) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, unit)
                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build()).asLong();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ATTO_RECOVERY_V3_DIR", matches = ".+")
    void unchangedClosedCorpus() throws Exception {
        String location = System.getenv("ATTO_RECOVERY_V3_DIR");
        assertNotNull(location, "explicit pinned v3 corpus required");
        Path dir = Path.of(location);
        var rows = Files.readAllLines(dir.resolve("expected.tsv"));
        assertEquals("case\tcategory\tvalue", rows.get(0));
        var seen = new HashSet<String>();
        int values = 0, zeros = 0;
        for (String row : rows.subList(1, rows.size())) {
            String[] fields = row.split("\\t", -1);
            assertEquals(3, fields.length);
            String label = fields[0];
            assertTrue(label.matches("[a-z]+(?:-[a-z]+)*"));
            assertTrue(seen.add(label));
            String source = Files.readString(dir.resolve(label + ".atto"));
            if ("ok".equals(fields[1])) {
                assertEquals(Long.parseLong(fields[2]), run(source, label), label);
                values++;
            } else {
                assertEquals("divide-zero", fields[1]);
                assertEquals("-", fields[2]);
                var ex = assertThrows(PolyglotException.class, () -> run(source, label), label);
                assertTrue(ex.getMessage().contains("ORES_I64_DIVISION_BY_ZERO"),
                        () -> label + " wrong classification: " + ex.getMessage());
                zeros++;
            }
        }
        assertEquals(8, values);
        assertEquals(2, zeros);
        System.out.println("JAVA_SHARED_V3_PASS values=8 divide_zero=2");
    }

    @Test void unsupportedThrowsRemainDenied() {
        for (String source : new String[] {
                "pub fnc main():int{throw 42;}",
                "pub fnc main():int{try{return Integer.div_trunc(1, 0);}catch(e){if e is type ArithmeticOverflowError{return 73;}else{throw other;}}finally{}}",
                "pub fnc main():int{try{return Integer.div_trunc(1, 0);}catch(e){throw e;}finally{}}",
                "pub fnc main():int{try{return Integer.div_trunc(1, 0);}catch(e){if e is type Error{return 73;}else{throw e;}}finally{}}",
                "pub fnc main():int{try{return Integer.div_trunc(1, 0);}catch(e){if e is type ArithmeticOverflowError{return 73;}else{throw e.message;}}finally{}}"
        }) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source), source);
            assertTrue(failure.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"), failure::getMessage);
        }
    }

    @Test void internalRethrowCannotBeSpelledInSource() {
        assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckStrictAtto(
                    "pub fnc main():int{rt $caught_rethrow(42);return 0;}"));
    }

    @Test void explicitReturnIsNotRethrow() throws Exception {
        assertEquals(99L, run("pub fnc main():int{try{return Integer.div_trunc(1, 0);}catch(err){if err is type ArithmeticOverflowError{return 73;}else{return 99;}}finally{}}", "explicit-return"));
    }
}
