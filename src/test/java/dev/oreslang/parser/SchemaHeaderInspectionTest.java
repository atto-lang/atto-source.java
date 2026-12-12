package dev.oreslang.parser;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Literal test vectors generated from atto-spec schema-header-v1.json blob 97176d2bfb6104c577dcff61054b0003314ddc82. */
public final class SchemaHeaderInspectionTest {
    @Test void boundedFieldContractEntailment() {
        SchemaFieldContractsTest.main(new String[0]);
    }

    @Test void boundedInheritanceResolution() {
        SchemaHeaderResolverTest.main(new String[0]);
    }

    @Test void syntheticTokenRegression() {
        SchemaHeaderTokenTest.main(new String[0]);
    }

    @Test void sharedAcceptedHeaders() {
        {
            var h = SchemaHeaderInspection.inspect("define schema X as");
            assertEquals(new SchemaHeader("X", false, null, List.of(), List.of()), h);
            assertEquals("define schema X as", h.format());
            assertEquals(h, SchemaHeaderInspection.inspect(h.format()));
        }
        {
            var h = SchemaHeaderInspection.inspect("define pub schema X implements Y extends Z conforms A,B as");
            assertEquals(new SchemaHeader("X", true, "Z", List.of("Y"), List.of("A", "B")), h);
            assertEquals("define pub schema X extends Z implements Y conforms A, B as", h.format());
            assertEquals(h, SchemaHeaderInspection.inspect(h.format()));
        }
        {
            var h = SchemaHeaderInspection.inspect("define schema X conforms A implements Y extends Z as");
            assertEquals(new SchemaHeader("X", false, "Z", List.of("Y"), List.of("A")), h);
            assertEquals("define schema X extends Z implements Y conforms A as", h.format());
            assertEquals(h, SchemaHeaderInspection.inspect(h.format()));
        }
        {
            var h = SchemaHeaderInspection.inspect("define schema X extends Z implements Y conforms A as");
            assertEquals(new SchemaHeader("X", false, "Z", List.of("Y"), List.of("A")), h);
            assertEquals("define schema X extends Z implements Y conforms A as", h.format());
            assertEquals(h, SchemaHeaderInspection.inspect(h.format()));
        }
        {
            var h = SchemaHeaderInspection.inspect("define\nschema X\nas");
            assertEquals(new SchemaHeader("X", false, null, List.of(), List.of()), h);
            assertEquals("define schema X as", h.format());
            assertEquals(h, SchemaHeaderInspection.inspect(h.format()));
        }
    }

    @Test void sharedRejectedHeaders() {
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X extends A,B as"), "header_reject_0");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X implements A implements B as"), "header_reject_1");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X conforms A,A as"), "header_reject_2");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define class X conforms A as"), "header_reject_3");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X conforms as"), "header_reject_4");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X implements as"), "header_reject_5");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X as end"), "header_reject_6");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X<T> as"), "header_reject_7");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X extends A.B as"), "header_reject_8");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X extends A extends B as"), "header_reject_9");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X conforms A, as"), "header_reject_10");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema contract as"), "header_reject_11");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X nope A as"), "header_reject_12");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X"), "header_reject_13");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema X // comment\nas"), "header_reject_14");
        assertThrows(IllegalArgumentException.class, () -> SchemaHeaderInspection.inspect("define schema xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx as"), "header_reject_15");
    }

    @Test void restrictedInspectionDoesNotEnableOrdinaryProgramParsing() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("define schema X as end"));
    }
}
