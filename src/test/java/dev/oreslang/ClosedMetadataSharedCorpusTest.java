package dev.oreslang;

import dev.oreslang.compiler.ClosedMetadataScalarV1;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Identical-source scalar metadata corpus from atto-compilers-parity-testing #95/#97. */
final class ClosedMetadataSharedCorpusTest {
    private static final String EXPECTED_SHA = "ccf59ae74522e98162320b3d099d67d73de17d01e32f3f6c1f535898757790ed";
    private record Case(String id, String want, String source) {}
    @TestFactory List<DynamicTest> sharedScalarCorpus() throws Exception {
        byte[] bytes;
        try (var in = getClass().getResourceAsStream("/metadata-scalar-v1/shared-90.tsv")) {
            assertNotNull(in, "missing pinned corpus");
            bytes = in.readNBytes(262145);
        }
        assertTrue(bytes.length <= 262144);
        assertEquals(EXPECTED_SHA, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        String data = new String(bytes, StandardCharsets.US_ASCII);
        assertTrue(data.endsWith("\n") && !data.contains("\r"));
        List<Case> cases = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (String row : data.substring(0, data.length()-1).split("\n", -1)) {
            String[] parts = row.split("\t", -1);
            assertEquals(3, parts.length);
            assertTrue(parts[0].matches("[a-z0-9-]+") && ids.add(parts[0]));
            assertTrue(parts[1].matches("reject|trap|0|-?[1-9][0-9]*"));
            if (!parts[1].equals("reject") && !parts[1].equals("trap")) Long.parseLong(parts[1]);
            byte[] decoded = Base64.getDecoder().decode(parts[2]);
            assertEquals(parts[2], Base64.getEncoder().encodeToString(decoded));
            assertTrue(decoded.length > 0 && decoded.length <= 4096);
            cases.add(new Case(parts[0], parts[1], StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(decoded)).toString()));
        }
        assertEquals(90, cases.size());
        assertEquals(13, cases.stream().filter(c -> c.want().equals("reject")).count());
        assertEquals(10, cases.stream().filter(c -> c.want().equals("trap")).count());
        return cases.stream().map(c -> DynamicTest.dynamicTest(c.id(), () -> execute(c))).toList();
    }
    private static void execute(Case c) {
        if (c.want().equals("reject")) {
            var ex = assertThrows(IllegalArgumentException.class, () -> ClosedMetadataScalarV1.lowerToCheckedSource(c.source()));
            assertEquals("E_METADATA_CLOSED", ex.getMessage());
            return;
        }
        assertNotNull(ClosedMetadataScalarV1.check(c.source()));
        String lowered = ClosedMetadataScalarV1.lowerToCheckedSource(c.source());
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            if (c.want().equals("trap")) {
                var ex = assertThrows(PolyglotException.class, () -> context.eval("ores", lowered));
                assertTrue(ex.getMessage().contains("ORES_I64_OVERFLOW"), ex::getMessage);
            } else {
                assertEquals(Long.parseLong(c.want()), context.eval("ores", lowered).asLong());
            }
        }
    }
}
