package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalReturnCanonicalTest {
    @Test void executeExactSharedCorpus() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("contracts/conditional-return-v1/boundaries.json"));
        assertTrue(bytes.length < 32768);
        MessageDigest gitBlob = MessageDigest.getInstance("SHA-1");
        gitBlob.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals("9ddd5f69103409c0155b7fdaf0276c7c3eda0b08",
                HexFormat.of().formatHex(gitBlob.digest(bytes)));
        int accepted = 0, rejected = 0;
        var ids = new HashSet<String>();
        try (var parser = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String key = parser.currentName();
                parser.nextToken();
                if (!key.equals("cases")) { parser.skipChildren(); continue; }
                assertEquals(JsonToken.START_ARRAY, parser.currentToken());
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                    String id = null, source = null, expect = null;
                    Long expected = null;
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        String field = parser.currentName();
                        parser.nextToken();
                        switch (field) {
                            case "id" -> id = parser.getText();
                            case "source" -> source = parser.getText();
                            case "expect" -> expect = parser.getText();
                            case "expectedReturn" -> expected = parser.getLongValue();
                            default -> fail("unexpected fixture field " + field);
                        }
                    }
                    assertNotNull(id);
                    assertTrue(ids.add(id), id);
                    assertNotNull(source);
                    var guest = Source.newBuilder("ores", source, id + ".atto").build();
                    try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                        if ("accept".equals(expect)) {
                            assertNotNull(expected);
                            assertEquals(expected.longValue(), context.eval(guest).asLong(), id);
                            accepted++;
                        } else {
                            assertEquals("reject", expect, id);
                            assertNull(expected);
                            String rejectedSource = source;
                            // The embedding currently wraps parser diagnostics as
                            // Polyglot internal errors. Independently require a
                            // direct typed admission diagnostic, not a VM crash.
                            var admission = assertThrows(IllegalArgumentException.class,
                                    () -> TypeChecker.checkTypesWithDiagnostics(
                                            Parser.parseStrictAtto(rejectedSource), true), id);
                            assertNotNull(admission.getMessage(), id);
                            assertFalse(admission.getMessage().isBlank(), id);
                            var failure = assertThrows(PolyglotException.class, () -> context.eval(guest), id);
                            assertNotNull(failure.getMessage(), id);
                            rejected++;
                        }
                    }
                }
            }
            assertNull(parser.nextToken());
        }
        assertEquals(10, accepted);
        assertEquals(10, rejected);
        System.out.printf("JAVA_CONDITIONAL_CANONICAL_PASS executed=%d rejected=%d%n", accepted, rejected);
    }
}
