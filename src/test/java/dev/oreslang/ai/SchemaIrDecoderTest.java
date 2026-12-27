package dev.oreslang.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class SchemaIrDecoderTest {

    private static final String GOLDEN =
            "{\"ir\":\"atto-typed-ai-schema-ir/v1\",\"version\":1,\"digest\":\"d5bca124da619f88\","
            + "\"limits\":{\"max_fields\":32,\"max_name\":64,\"max_string\":1024,\"max_input\":16384,"
            + "\"max_prompt\":8192,\"max_chunks\":128,\"max_attempts\":8,\"max_deadline_ms\":60000},"
            + "\"fields\":[{\"name\":\"age\",\"kind\":\"integer\"},"
            + "{\"name\":\"name\",\"kind\":\"string\"},"
            + "{\"name\":\"active\",\"kind\":\"boolean\"}]}";

    private static SchemaIrPlan plan() {
        return SchemaIrDescriptor.parse(GOLDEN).toPlan();
    }

    @Test
    void decodesGoldenRecordInPlanOrder() {
        SchemaIrRecord record = SchemaIrDecoder.decode(
                "{\"age\":42,\"name\":\"Ada\",\"active\":true}", plan(), false);
        assertEquals(3, record.count());
        assertEquals(SchemaIrRecord.Value.integer(42), record.value(0));
        assertEquals(SchemaIrRecord.Value.string("Ada"), record.value(1));
        assertEquals(SchemaIrRecord.Value.bool(true), record.value(2));
        assertFalse(record.repaired());
    }

    @Test
    void decodesFieldsOutOfOrder() {
        SchemaIrRecord record = SchemaIrDecoder.decode(
                "{\"active\":false,\"name\":\"Bo\",\"age\":-7}", plan(), false);
        assertEquals(SchemaIrRecord.Value.integer(-7), record.value(0));
        assertEquals(SchemaIrRecord.Value.string("Bo"), record.value(1));
        assertEquals(SchemaIrRecord.Value.bool(false), record.value(2));
    }

    @Test
    void decodesI64Bounds() {
        assertEquals(Long.MAX_VALUE, SchemaIrDecoder.decode(
                "{\"age\":9223372036854775807,\"name\":\"\",\"active\":true}", plan(), false)
                .value(0).integer());
        assertEquals(Long.MIN_VALUE, SchemaIrDecoder.decode(
                "{\"age\":-9223372036854775808,\"name\":\"\",\"active\":true}", plan(), false)
                .value(0).integer());
    }

    @Test
    void rejectsIntegerOverflowAndLeadingZeros() {
        assertStatus(SchemaIrDecodeException.Status.RANGE,
                "{\"age\":9223372036854775808,\"name\":\"\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.RANGE,
                "{\"age\":-9223372036854775809,\"name\":\"\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.SYNTAX,
                "{\"age\":01,\"name\":\"\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.TYPE,
                "{\"age\":\"42\",\"name\":\"\",\"active\":true}");
    }

    @Test
    void rejectsUnknownDuplicateAndMissingFields() {
        assertStatus(SchemaIrDecodeException.Status.FIELD,
                "{\"age\":1,\"name\":\"\",\"active\":true,\"extra\":1}");
        assertStatus(SchemaIrDecodeException.Status.FIELD,
                "{\"age\":1,\"age\":2,\"name\":\"\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.FIELD,
                "{\"age\":1,\"name\":\"\"}");
    }

    @Test
    void rejectsWrongTypesAndTrailingData() {
        assertStatus(SchemaIrDecodeException.Status.TYPE,
                "{\"age\":1,\"name\":\"\",\"active\":1}");
        assertStatus(SchemaIrDecodeException.Status.TYPE,
                "{\"age\":1,\"name\":true,\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.SYNTAX,
                "{\"age\":1,\"name\":\"\",\"active\":true}x");
        assertStatus(SchemaIrDecodeException.Status.SYNTAX,
                "{\"age\":1,\"name\":\"\",\"active\":true,}");
    }

    @Test
    void recoverRepairsSingleTrailingCommaOnly() {
        SchemaIrRecord record = SchemaIrDecoder.decode(
                "{\"age\":1,\"name\":\"\",\"active\":true,}", plan(), true);
        assertTrue(record.repaired());
        assertEquals(SchemaIrRecord.Value.integer(1), record.value(0));
        assertStatus(SchemaIrDecodeException.Status.SYNTAX,
                "{\"age\":1,\"name\":\"\",\"active\":true,,}", true);
    }

    @Test
    void decodesStringEscapesAndSurrogatePairs() {
        SchemaIrRecord record = SchemaIrDecoder.decode(
                "{\"age\":0,\"name\":\"a\\n\\u0041\\ud83d\\ude00\",\"active\":true}", plan(), false);
        assertEquals("a\nA\uD83D\uDE00", record.value(1).stringValue());
    }

    @Test
    void rejectsBadEscapesAndUnpairedSurrogates() {
        assertStatus(SchemaIrDecodeException.Status.SYNTAX,
                "{\"age\":0,\"name\":\"\\q\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.UNICODE,
                "{\"age\":0,\"name\":\"\\ud83d\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.UNICODE,
                "{\"age\":0,\"name\":\"\\ud83d\\u0041\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.UNICODE,
                "{\"age\":0,\"name\":\"\\ude00\",\"active\":true}");
    }

    @Test
    void enforcesInputAndStringBudgets() {
        assertStatus(SchemaIrDecodeException.Status.BUDGET,
                "{\"age\":0,\"name\":\"" + "x".repeat(1025) + "\",\"active\":true}");
        assertStatus(SchemaIrDecodeException.Status.BUDGET,
                "{\"age\":0,\"name\":\"" + "x".repeat(20000) + "\",\"active\":true}");
    }

    @Test
    void failedDecodeYieldsNoPartialRecord() {
        // A bad last field must not leak the earlier good fields.
        assertThrows(SchemaIrDecodeException.class, () -> SchemaIrDecoder.decode(
                "{\"age\":1,\"name\":\"ok\",\"active\":\"yes\"}", plan(), false));
    }

    @Test
    void decodesFromHandBuiltPlan() {
        SchemaIrPlan handBuilt = new SchemaIrPlan(List.of(
                new SchemaIrDescriptor.Field("count", SchemaIrDescriptor.Kind.INTEGER)));
        SchemaIrRecord record = SchemaIrDecoder.decode("{\"count\":9}", handBuilt, false);
        assertEquals(SchemaIrRecord.Value.integer(9), record.value(0));
    }

    private static void assertStatus(SchemaIrDecodeException.Status expected, String input) {
        assertStatus(expected, input, false);
    }

    private static void assertStatus(SchemaIrDecodeException.Status expected, String input,
                                     boolean recover) {
        SchemaIrDecodeException error = assertThrows(SchemaIrDecodeException.class,
                () -> SchemaIrDecoder.decode(input, plan(), recover));
        assertEquals(expected, error.status(), error.getMessage());
    }
}
