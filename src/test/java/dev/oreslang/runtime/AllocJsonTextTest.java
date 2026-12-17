package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class AllocJsonTextTest {
    @Test
    void parsesStrictTreeAndPreservesDeterministicOrder() {
        OresJsonValue value = AllocJsonText.parse(
                "{\"name\":\"Ada\",\"enabled\":true,\"items\":[1,null,\"🚀\"]}");

        assertEquals(
                "{\"name\":\"Ada\",\"enabled\":true,\"items\":[1,null,\"🚀\"]}",
                OresJsonValue.stringify(value));
    }

    @Test
    void canonicalEncoderPreservesNestedWireShapeAndEscapes() {
        String nested = "{\"foo\":{\"hi\":5,\"bar\":{\"m\":3,\"a\":{\"b\":7}}}}";
        assertEquals(nested, OresJsonValue.stringify(AllocJsonText.parse(nested)));
        String escaped = "{\"text\":\"a\\\\b\\\"c\\n\\t\\u0001\"}";
        assertEquals(escaped, OresJsonValue.stringify(AllocJsonText.parse(escaped)));
        String large = "{\"large\":123456789012345678901234567890,\"name\":\"Ada\"}";
        assertEquals(large, OresJsonValue.stringify(AllocJsonText.parse(large)));
    }

    @Test
    void preservesIntegersBeyondJavascriptSafeRangeExactly() {
        OresJsonValue value = AllocJsonText.parse(
                "{\"n\":900719925474099312345678901234567890}");

        assertEquals(
                "{\"n\":900719925474099312345678901234567890}",
                OresJsonValue.stringify(value));
    }

    @Test
    void rejectsDuplicateKeysInsteadOfChoosingFirstOrLast() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("{\"x\":1,\"x\":2}"));

        assertTrue(failure.getMessage().contains("duplicate object key"),
                failure.getMessage());
    }

    @Test
    void rejectsNonJsonNumberGrammar() {
        for (String source : new String[]{"01", "1.", "1e", "+1", "NaN", "Infinity"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> AllocJsonText.parse(source),
                    source);
        }
    }

    @Test
    void jsonNumbersAndUnicodeEscapeHexDigitsMustBeAscii() {
        for (String invalid : new String[]{
                "1\u0662", "1.\u0662", "1e\u0662", "-1\uFF12",
                "\"\\u00" + '\u0661' + "0\"",
                "\"\\u00" + '\uFF21' + "0\"",
                "{\"a\":1,\"\\u006" + '\uFF11' + "\":2}"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> AllocJsonText.parse(invalid), invalid);
        }
        assertEquals("12", OresJsonValue.stringify(AllocJsonText.parse("12")));
        assertEquals("\"A\"", OresJsonValue.stringify(AllocJsonText.parse("\"\\u0041\"")));
        assertEquals("\"é\"", OresJsonValue.stringify(AllocJsonText.parse("\"\\u00e9\"")));
        assertEquals("\"é\"", OresJsonValue.stringify(AllocJsonText.parse("\"\\u00E9\"")));
        // Unicode itself is legal in literal string content, not grammar digits.
        assertEquals("\"٢\"", OresJsonValue.stringify(AllocJsonText.parse("\"٢\"")));
        assertThrows(IllegalArgumentException.class,
                () -> AllocJsonText.parse("{\"a\":1,\"\\u0061\":2}"));
    }

    @Test
    void rejectsTrailingCommaCommentsAndTrailingData() {
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("{\"x\":1,}"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("[1,]"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("{/*x*/\"x\":1}"));
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("true false"));
    }

    @Test
    void rejectsMalformedUnicodeAndControlCharacters() {
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("\"\\uD800\""));
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("\"\\uDC00\""));
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse("\"line\nraw\""));

        assertEquals(
                "\"🚀\"",
                OresJsonValue.stringify(AllocJsonText.parse("\"\\uD83D\\uDE80\"")));
    }

    @Test
    void rejectsExcessiveNestingBeforePublishingAValue() {
        String nested = "[".repeat(140) + "0" + "]".repeat(140);
        assertThrows(
                IllegalArgumentException.class,
                () -> AllocJsonText.parse(nested));
    }

    @Test
    void containerQuotaRejectsBeforeParsingExcessMember() {
        int cap = Math.min(OresKeyedMap.MAX_ENTRIES, OresJsonValue.MAX_ARRAY_ITEMS);
        StringBuilder object = new StringBuilder("{");
        for (int i = 0; i < cap; i++) {
            if (i != 0) object.append(',');
            object.append('"').append(i).append("\":0");
        }
        assertEquals(cap, ((OresJsonValue.ObjectValue)
                AllocJsonText.parse(object + "}")).fields().size());
        IllegalArgumentException objectLimit = assertThrows(IllegalArgumentException.class,
                () -> AllocJsonText.parse(object + ",\"excess\":["));
        assertTrue(objectLimit.getMessage().contains("object exceeds entry limit"),
                objectLimit.getMessage());
        String array = "[" + "0,".repeat(cap - 1) + "0";
        assertInstanceOf(OresJsonValue.ArrayValue.class, AllocJsonText.parse(array + "]"));
        IllegalArgumentException arrayLimit = assertThrows(IllegalArgumentException.class,
                () -> AllocJsonText.parse(array + ",["));
        assertTrue(arrayLimit.getMessage().contains("array exceeds entry limit"),
                arrayLimit.getMessage());
    }

    @Test
    void keyQuotaRejectsBeforeParsingMemberValue() {
        String tooLong = "x".repeat(OresKeyedMap.MAX_TEXT_KEY_BYTES + 1);
        IllegalArgumentException keyLimit = assertThrows(IllegalArgumentException.class,
                () -> AllocJsonText.parse("{\"" + tooLong + "\":["));
        assertTrue(keyLimit.getMessage().contains("key exceeds tagged wire length budget"),
                keyLimit.getMessage());
        StringBuilder object = new StringBuilder("{");
        long remaining = OresKeyedMap.MAX_KEY_SET_WIRE_BYTES;
        int admitted = 0;
        while (true) {
            String prefix = Integer.toString(admitted) + ":";
            String key = prefix + "x".repeat(OresKeyedMap.MAX_TEXT_KEY_BYTES - prefix.length());
            int bytes = SymbolPropertyKeyCodec.encodedWireLength(key);
            if (admitted != 0) object.append(',');
            object.append('"').append(key).append("\":");
            if (bytes > remaining) {
                object.append('['); // malformed value must not mask key quota
                break;
            }
            object.append('0');
            remaining -= bytes;
            admitted++;
        }
        assertTrue(admitted < OresKeyedMap.MAX_ENTRIES);
        IllegalArgumentException aggregate = assertThrows(IllegalArgumentException.class,
                () -> AllocJsonText.parse(object.toString()));
        assertTrue(aggregate.getMessage().contains("aggregate key byte budget"),
                aggregate.getMessage());
    }

    @Test
    void exactDecodedKeyIdentitySurvivesHashCollisions() {
        // Java String collision, and the Zorde base-257 rolling-hash collision.
        assertNotEquals("Aa", "BB");
        assertEquals("Aa".hashCode(), "BB".hashCode());
        for (String wire : new String[]{
                "{\"Aa\":1,\"BB\":2}",
                "{\"BB\":2,\"Aa\":1}",
                "{\"WMeHpAB\":1,\"TZIrKXH\":2}",
                "{\"TZIrKXH\":2,\"WMeHpAB\":1}"
        }) {
            assertEquals(wire, OresJsonValue.stringify(AllocJsonText.parse(wire)));
        }
        for (String duplicate : new String[]{
                "{\"Aa\":1,\"BB\":2,\"\\u0041a\":3}",
                "{\"WMeHpAB\":1,\"TZIrKXH\":2,\"\\u0057MeHpAB\":3}"
        }) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> AllocJsonText.parse(duplicate));
            assertTrue(failure.getMessage().contains("duplicate object key"), failure.getMessage());
        }
    }

    @Test
    void parseReturnsCanonicalJsonObjectRuntimeNotHostMap() {
        OresJsonValue parsed = AllocJsonText.parse("{\"x\":1}");
        assertInstanceOf(OresJsonValue.ObjectValue.class, parsed);
        OresJsonValue.ObjectValue object = (OresJsonValue.ObjectValue) parsed;
        assertEquals(OresKeyedMap.KeyDomain.STRING, object.fields().keyDomain());
        assertEquals(OresKeyedMap.ValueDomain.JSON, object.fields().valueDomain());
    }
}
