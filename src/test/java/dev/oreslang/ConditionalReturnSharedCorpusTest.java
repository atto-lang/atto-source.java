package dev.oreslang;

import dev.oreslang.parser.Parser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalReturnSharedCorpusTest {
    private static long run(String source) {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            return context.eval("ores", source).asLong();
        }
    }

    @Test void sharedCanonicalSignedSelectors() throws Exception {
        String path = System.getenv("ATTO_SELECTOR_CORPUS_TSV");
        Assumptions.assumeTrue(path != null && !path.isBlank(), "Use the exact corpus workflow");
        var rows = Files.readAllLines(Path.of(path), StandardCharsets.UTF_8);
        assertEquals(318, rows.size());
        var ids = new HashSet<String>();
        int accepted=0, rejected=0;
        for (String line : rows) {
            String[] cells = line.split("\t", -1);
            assertEquals(4, cells.length);
            String id = cells[0];
            assertTrue(ids.add(id), id);
            String source = new String(Base64.getDecoder().decode(cells[3]), StandardCharsets.UTF_8);
            if (cells[1].equals("reject")) {
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), id);
                assertEquals(42L, run("pub fnc main(): int { return? 42; return 1; }"), id+" recovery");
                rejected++;
            } else {
                assertEquals("accept", cells[1], id);
                assertEquals(Long.parseLong(cells[2]), run(source), id);
                accepted++;
            }
        }
        assertEquals(314, accepted);
        assertEquals(4, rejected);
        System.out.println("JVM_SELECTOR_CORPUS_PASS accepted="+accepted+" rejected="+rejected);
    }
}
