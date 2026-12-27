package dev.oreslang.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class SchemaIrDescriptorTest {

    // Golden vector from atto-typed-ai-schema-ir: age/name/active,
    // version 1, digest d5bca124da619f88.
    private static final String GOLDEN =
            "{\"ir\":\"atto-typed-ai-schema-ir/v1\",\"version\":1,\"digest\":\"d5bca124da619f88\","
            + "\"limits\":{\"max_fields\":32,\"max_name\":64,\"max_string\":1024,\"max_input\":16384,"
            + "\"max_prompt\":8192,\"max_chunks\":128,\"max_attempts\":8,\"max_deadline_ms\":60000},"
            + "\"fields\":[{\"name\":\"age\",\"kind\":\"integer\"},"
            + "{\"name\":\"name\",\"kind\":\"string\"},"
            + "{\"name\":\"active\",\"kind\":\"boolean\"}]}";

    @Test
    void parsesGoldenDescriptor() {
        SchemaIrDescriptor descriptor = SchemaIrDescriptor.parse(GOLDEN);
        assertEquals(3, descriptor.fields().size());
        assertEquals(new SchemaIrDescriptor.Field("age", SchemaIrDescriptor.Kind.INTEGER),
                descriptor.fields().get(0));
        assertEquals(new SchemaIrDescriptor.Field("name", SchemaIrDescriptor.Kind.STRING),
                descriptor.fields().get(1));
        assertEquals(new SchemaIrDescriptor.Field("active", SchemaIrDescriptor.Kind.BOOLEAN),
                descriptor.fields().get(2));
        assertEquals("d5bca124da619f88", descriptor.digestHex());
        assertEquals(SchemaIrDescriptor.Limits.REFERENCE, descriptor.limits());
    }

    @Test
    void digestMatchesSharedIrGoldenVector() {
        List<SchemaIrDescriptor.Field> fields = List.of(
                new SchemaIrDescriptor.Field("age", SchemaIrDescriptor.Kind.INTEGER),
                new SchemaIrDescriptor.Field("name", SchemaIrDescriptor.Kind.STRING),
                new SchemaIrDescriptor.Field("active", SchemaIrDescriptor.Kind.BOOLEAN));
        assertEquals("d5bca124da619f88",
                SchemaIrDescriptor.computeDigest(fields, 1, SchemaIrDescriptor.Limits.REFERENCE));
    }

    @Test
    void lowersToDecoderPlanInDeclarationOrder() {
        SchemaIrPlan plan = SchemaIrDescriptor.parse(GOLDEN).toPlan();
        assertEquals(3, plan.count());
        assertEquals("age", plan.name(0));
        assertEquals(SchemaIrDescriptor.Kind.INTEGER, plan.kind(0));
        assertEquals("name", plan.name(1));
        assertEquals(SchemaIrDescriptor.Kind.STRING, plan.kind(1));
        assertEquals("active", plan.name(2));
        assertEquals(SchemaIrDescriptor.Kind.BOOLEAN, plan.kind(2));
    }

    @Test
    void rejectsTamperedDigestVersionAndLimits() {
        assertSchema(GOLDEN.replace("d5bca124da619f88", "d5bca124da619f89"));
        assertSchema(GOLDEN.replace("\"version\":1", "\"version\":2"));
        assertSchema(GOLDEN.replace("\"max_input\":16384", "\"max_input\":16383"));
        assertSchema(GOLDEN.replace("\"ir\":\"atto-typed-ai-schema-ir/v1\"",
                "\"ir\":\"other/v1\""));
    }

    @Test
    void rejectsBadKindNameAndDuplicates() {
        assertSchema(GOLDEN.replace("\"kind\":\"string\"", "\"kind\":\"float\""));
        assertSchema(GOLDEN.replace("\"name\":\"name\"", "\"name\":\"Age\""));
        assertSchema(GOLDEN.replace("\"name\":\"active\"", "\"name\":\"age\""));
    }

    @Test
    void rejectsEmptyFieldsAndTrailingData() {
        assertSchema("{\"ir\":\"atto-typed-ai-schema-ir/v1\",\"version\":1,"
                + "\"digest\":\"0000000000000000\",\"limits\":{\"max_fields\":32,\"max_name\":64,"
                + "\"max_string\":1024,\"max_input\":16384,\"max_prompt\":8192,\"max_chunks\":128,"
                + "\"max_attempts\":8,\"max_deadline_ms\":60000},\"fields\":[]}");
        SchemaIrException error = assertThrows(SchemaIrException.class,
                () -> SchemaIrDescriptor.parse(GOLDEN + "x"));
        assertEquals(SchemaIrException.Status.SYNTAX, error.status());
    }

    @Test
    void fieldOrderIsPartOfTheDigest() {
        String swapped = GOLDEN.replace(
                "\"fields\":[{\"name\":\"age\",\"kind\":\"integer\"},{\"name\":\"name\",\"kind\":\"string\"}",
                "\"fields\":[{\"name\":\"name\",\"kind\":\"string\"},{\"name\":\"age\",\"kind\":\"integer\"}");
        assertSchema(swapped);
    }

    @Test
    void planRejectsInvalidShapes() {
        assertThrows(SchemaIrException.class, () -> new SchemaIrPlan(List.of()));
        assertThrows(SchemaIrException.class, () -> new SchemaIrPlan(List.of(
                new SchemaIrDescriptor.Field("age", SchemaIrDescriptor.Kind.INTEGER),
                new SchemaIrDescriptor.Field("age", SchemaIrDescriptor.Kind.STRING))));
    }

    private static void assertSchema(String json) {
        SchemaIrException error = assertThrows(SchemaIrException.class,
                () -> SchemaIrDescriptor.parse(json));
        assertEquals(SchemaIrException.Status.SCHEMA, error.status(), error.getMessage());
    }
}
