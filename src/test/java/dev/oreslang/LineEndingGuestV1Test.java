package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.parser.Lexer;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class LineEndingGuestV1Test {
    @TempDir Path temp;

    @Test void exactSharedCorpusExecutesAndRejectsBeforeGuest() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("contracts/conformance/line-ending-guest-v1.json"));
        var hash = MessageDigest.getInstance("SHA-1");
        hash.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals("8502f060767c510d3552545a8110489fc63c76dc", HexFormat.of().formatHex(hash.digest(bytes)));
        int positive = 0, negative = 0;
        var ids = new HashSet<String>();
        try (var parser = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                String field = parser.currentName();
                parser.nextToken();
                if (!field.equals("cases")) {
                    parser.skipChildren();
                    continue;
                }
                assertEquals(JsonToken.START_ARRAY, parser.currentToken());
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                    String id = null, hex = null, kind = null, phase = null;
                    int expected = 0;
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                        String key = parser.currentName();
                        parser.nextToken();
                        switch (key) {
                            case "id" -> id = parser.getText();
                            case "sourceHex" -> hex = parser.getText();
                            case "expected" -> {
                                assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                                while (parser.nextToken() != JsonToken.END_OBJECT) {
                                    String k = parser.currentName();
                                    parser.nextToken();
                                    switch (k) {
                                        case "kind" -> kind = parser.getText();
                                        case "value" -> expected = parser.getIntValue();
                                        case "phase" -> phase = parser.getText();
                                        default -> fail("unexpected oracle field " + k);
                                    }
                                }
                            }
                            default -> fail("unexpected case field " + key);
                        }
                    }
                    assertNotNull(id);
                    assertTrue(id.matches("[a-z-]+") && ids.add(id), id);
                    assertNotNull(hex);
                    assertTrue(hex.matches("(?:[0-7][0-9a-f])+"), id);
                    byte[] source = HexFormat.of().parseHex(hex);
                    Path entry = temp.resolve(id + ".atto");
                    Files.write(entry, source);
                    if ("return".equals(kind)) {
                        assertEquals(42, expected, id);
                        var stdout = new ByteArrayOutputStream();
                        var stderr = new ByteArrayOutputStream();
                        var actual = LinkedProgramRunner.runWithExitStatus(entry,
                                IsolatePolicy.developer(), ExecutionProfile.serverJit(), stdout, stderr);
                        assertNotNull(actual.build(), id);
                        assertEquals(42, actual.exitStatus(), id);
                        assertEquals("", stdout.toString(StandardCharsets.UTF_8), id);
                        positive++;
                    } else {
                        assertEquals("reject", kind, id);
                        assertEquals("compile", phase, id);
                        var lexical = assertThrows(IllegalArgumentException.class,
                                () -> new Lexer(new String(source, StandardCharsets.US_ASCII)).scan());
                        assertTrue(lexical.getMessage().contains("unterminated block comment"), lexical.getMessage());
                        var denied = assertThrows(RuntimeException.class,
                                () -> LinkedProgramRunner.validate(entry, Map.of()));
                        assertTrue(denied.getMessage().contains("unterminated block comment"), denied.getMessage());
                        negative++;
                    }
                }
            }
            assertNull(parser.nextToken());
        }
        assertEquals(12, ids.size());
        assertEquals(9, positive);
        assertEquals(3, negative);
        System.out.println("JAVA_LINE_ENDING_GUESTS positive=9 negative=3");
    }
}
