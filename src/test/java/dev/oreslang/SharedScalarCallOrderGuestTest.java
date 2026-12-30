package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import static org.junit.jupiter.api.Assertions.*;

final class SharedScalarCallOrderGuestTest {
    @TempDir Path temp;
    @Test void canonicalCallOrderGuests() throws Exception {
        var ids = new HashSet<String>();
        int executed = 0;
        String first = null;
        try (var parser = new JsonFactory().createParser(Path.of("fixtures/incremental-scalar-call-order-v1.json").toFile())) {
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            boolean found = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                String key = parser.currentName();
                parser.nextToken();
                if (!key.equals("cases")) { parser.skipChildren(); continue; }
                assertFalse(found);
                found = true;
                assertEquals(JsonToken.START_ARRAY, parser.currentToken());
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                    String id = null, source = null;
                    Integer expected = null;
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                        String field = parser.currentName();
                        parser.nextToken();
                        switch (field) {
                            case "id" -> id = parser.getText();
                            case "source" -> source = parser.getText();
                            case "expected_exit" -> expected = parser.getIntValue();
                            default -> parser.skipChildren();
                        }
                    }
                    assertNotNull(id); assertNotNull(source); assertNotNull(expected);
                    assertTrue(id.matches("order-[0-9][0-9]-(original|swapped)"));
                    assertTrue(ids.add(id), id);
                    assertEquals(id.endsWith("-swapped") ? 210 : 120, expected.intValue());
                    Path entry = Files.writeString(temp.resolve(id + ".atto"), source);
                    assertNotNull(LinkedProgramRunner.validate(entry));
                    var out = new ByteArrayOutputStream();
                    var err = new ByteArrayOutputStream();
                    var result = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                            ExecutionProfile.serverJit(), out, err);
                    assertEquals(expected.intValue(), result.exitStatus(), id);
                    assertEquals(0, out.size(), id);
                    assertEquals(0, err.size(), id);
                    if (first == null) first = source;
                    executed++;
                }
            }
            assertTrue(found);
            assertNull(parser.nextToken());
        }
        assertEquals(48, executed);
        assertNotNull(first);
        for (String bad : new String[] {first.replace("pair(a(),b())", "missing(a(),b())"),
                first.replace("pair(a(),b())", "pair(a())")}) {
            assertNotEquals(first, bad);
            Path entry = Files.createTempFile(temp, "negative-", ".atto");
            Files.writeString(entry, bad);
            assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(entry));
        }
        System.out.println("JAVA_SCALAR_CALL_ORDER_PASS executed=48 negative=2 profile=serverJit");
    }
}
