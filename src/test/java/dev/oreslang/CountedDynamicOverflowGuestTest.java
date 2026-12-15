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
final class CountedDynamicOverflowGuestTest {
    @Test void exactBoundaryGuestCorpus() throws Exception {
        var path = java.nio.file.Path.of("tests/fixtures/counted-dynamic-overflow-v1.json");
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
                    OresCompiler.parseAndTypeCheck(source);
                    if ("run".equals(mode)) {
                        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                            assertEquals(expected, context.eval(Source.newBuilder(OresLanguage.ID, source,id+".atto")
                                .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(),id);
                        }
                    } else {
                        assertTrue(java.util.Set.of("overflow","invalid-count").contains(mode));
                        String guest = source, name = id;
                        for(int attempt=0;attempt<2;attempt++){
                            try(var context=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()){
                                var failure=assertThrows(org.graalvm.polyglot.PolyglotException.class,()->context.eval(
                                    Source.newBuilder(OresLanguage.ID,guest,name+".atto").mimeType(OresLanguage.MIME_TYPE).buildLiteral()),id);
                                assertTrue(failure.getMessage().toLowerCase(java.util.Locale.ROOT).contains("invalid-count".equals(mode)?"selectcountinvalid":"overflow"),failure::getMessage);
                            }
                        }
                    }
                    count++;
                    System.out.println("COUNTED_DYNAMIC_OVERFLOW_PASS "+id);
                }
            }
        }
        assertEquals(11,count);
    }
}
