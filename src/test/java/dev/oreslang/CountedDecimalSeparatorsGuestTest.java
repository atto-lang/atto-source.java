package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class CountedDecimalSeparatorsGuestTest {
    @Test void exactBoundaryGuestCorpus() throws Exception {
        var path = java.nio.file.Path.of("tests/fixtures/counted-decimal-separators-v1.json");
        int count = 0;
        try (var parser = new JsonFactory().createParser(path.toFile())) {
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                parser.nextToken();
                if (!"cases".equals(field)) { parser.skipChildren(); continue; }
                assertEquals(JsonToken.START_ARRAY, parser.currentToken());
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                    String id = null, source = null, mode = null;
                    long expected = 0;
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        String key = parser.currentName();
                        parser.nextToken();
                        switch (key) {
                            case "id" -> id = parser.getText();
                            case "source" -> source = parser.getText();
                            case "mode" -> mode = parser.getText();
                            case "expected" -> expected = parser.getLongValue();
                            default -> parser.skipChildren();
                        }
                    }
                    assertNotNull(id); assertNotNull(source);
                    if ("run".equals(mode)) {
                        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                            assertEquals(expected, context.eval(Source.newBuilder(OresLanguage.ID, source,id+".atto")
                                .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(),id);
                        }
                    } else {
                        assertEquals("reject",mode);
                        String rejected = source;
                        var failure = assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheck(rejected),id);
                        String message = failure.getMessage().toLowerCase(java.util.Locale.ROOT);
                        if (id.contains("separator"))
                            assertTrue(message.contains("integer separator"), failure::getMessage);
                        else
                            assertTrue(message.contains("literal") || message.contains("integer") && message.contains("range"), failure::getMessage);
                    }
                    count++;
                    System.out.println("COUNTED_DECIMAL_PASS "+id);
                }
            }
        }
        assertEquals(8,count);
    }
}
