package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

// JVM/Truffle guest execution candidate; no Native Image or exact-source parity claim.
final class ResearchLazyDivisionGuestTest {
    private static final String WRAPPER = "pub fnc main(): int { return 0; }";
    private static final String PIN = "327ce5e87e0dfee41702c7595cf422ecccd1ba40";
    private static String literal(long value) {
        return value == Long.MIN_VALUE ? "(-9223372036854775807 - 1)" : "(" + value + ")";
    }

    @TestFactory
    Stream<DynamicTest> lazySignedDivisionMatchesSharedCorpus() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("tests/fixtures/research-lazy-division-corpus-v1.json"));
        assertTrue(bytes.length > 0 && bytes.length < 65536);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals(PIN, HexFormat.of().formatHex(digest.digest(bytes)));
        String source = null;
        List<Map<String, String>> rows = new ArrayList<>();
        try (JsonParser parser = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, parser.nextToken());
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                switch (name) {
                    case "schema" -> assertEquals("atto.research-lazy-division.v1", parser.getText());
                    case "source" -> source = parser.getText();
                    case "scope" -> assertEquals(JsonToken.VALUE_STRING, value);
                    case "cases" -> {
                        assertEquals(JsonToken.START_ARRAY, value);
                        while (parser.nextToken() != JsonToken.END_ARRAY) {
                            assertEquals(JsonToken.START_OBJECT, parser.currentToken());
                            Map<String, String> row = new HashMap<>();
                            while (parser.nextToken() != JsonToken.END_OBJECT) {
                                assertEquals(JsonToken.FIELD_NAME, parser.currentToken());
                                String key = parser.currentName();
                                assertFalse(row.containsKey(key));
                                JsonToken item = parser.nextToken();
                                assertTrue(item == JsonToken.VALUE_STRING || item == JsonToken.VALUE_NULL);
                                row.put(key, item == JsonToken.VALUE_NULL ? null : parser.getText());
                            }
                            assertEquals(Set.of("flag", "a", "b", "expected", "fault"), row.keySet());
                            rows.add(row);
                        }
                    }
                    default -> fail("unexpected corpus field " + name);
                }
            }
            assertNull(parser.nextToken());
        }
        assertNotNull(source);
        assertEquals(1, source.split(java.util.regex.Pattern.quote(WRAPPER), -1).length - 1);
        assertEquals(72, rows.size());
        List<DynamicTest> tests = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int values = 0, zero = 0, overflow = 0;
        for (Map<String, String> row : rows) {
            long flag = Long.parseLong(row.get("flag"));
            long a = Long.parseLong(row.get("a")), b = Long.parseLong(row.get("b"));
            assertTrue(flag == 0 || flag == 1);
            String id = flag + ":" + a + ":" + b;
            assertTrue(seen.add(id));
            BigInteger exact = flag == 0 ? BigInteger.valueOf(42) :
                    b == 0 ? null : BigInteger.valueOf(a).divide(BigInteger.valueOf(b));
            String fault = exact == null ? "division_by_zero" : exact.bitLength() > 63 ? "integer_overflow" : null;
            assertEquals(fault, row.get("fault"));
            assertEquals(fault == null ? exact.toString() : null, row.get("expected"));
            if (fault == null) values++; else if (fault.equals("division_by_zero")) zero++; else overflow++;
            String guest = source.replace(WRAPPER, "pub fnc main(): int { return choose("
                    + literal(flag) + "," + literal(a) + "," + literal(b) + "); }");
            tests.add(DynamicTest.dynamicTest(id, () -> {
                try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                    Source unit = Source.newBuilder("ores", guest, "research-lazy-division.atto").build();
                    if (fault == null) {
                        var actual = context.eval(unit);
                        assertTrue(actual.fitsInLong());
                        assertEquals(exact.longValueExact(), actual.asLong());
                    } else {
                        String want = fault.equals("division_by_zero") ? "ORES_I64_DIVISION_BY_ZERO" : "ORES_I64_OVERFLOW";
                        String other = fault.equals("division_by_zero") ? "ORES_I64_OVERFLOW" : "ORES_I64_DIVISION_BY_ZERO";
                        PolyglotException failure = assertThrows(PolyglotException.class, () -> context.eval(unit));
                        assertTrue(failure.getMessage().contains(want), failure::getMessage);
                        assertFalse(failure.getMessage().contains(other), failure::getMessage);
                    }
                }
            }));
        }
        assertEquals(65, values);
        assertEquals(6, zero);
        assertEquals(1, overflow);
        return tests.stream();
    }
}
