package dev.oreslang;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, unit = TimeUnit.MINUTES)
final class SharedNestedRecoveryV3Test {
    private static long run(String source, String label) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, label + ".atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asLong();
        }
    }

    @Test void unchangedClosedCorpus() throws Exception {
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

    @Test void explicitReturnIsNotRethrow() throws Exception {
        assertEquals(99L, run("pub fnc main():int{try{return 1/0;}catch(err){if err is type ArithmeticOverflowError{return 73;}else{return 99;}}finally{}}", "explicit-return"));
    }
}
