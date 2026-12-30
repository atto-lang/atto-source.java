package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.parser.PlacementSyntax;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PlacementPreviewTest {
    @Test void orderedFieldsAndPolicyForms() {
        var p = Parser.parsePlacementPreview(
                "with { telemetry: true, affinity: policy, max_parallelism: 2, }",
                PlacementSyntax.Target.ACTOR);
        assertEquals(List.of(PlacementSyntax.Field.TELEMETRY, PlacementSyntax.Field.AFFINITY,
                PlacementSyntax.Field.MAX_PARALLELISM),
                p.fields().stream().map(PlacementSyntax.Entry::field).toList());
        assertTrue(Parser.parsePlacementPreview("with {}", PlacementSyntax.Target.TASK).empty());
        for (String source : List.of("with policy", "with (policy)", "with (choose(1))"))
            assertNotNull(Parser.parsePlacementPreview(source, PlacementSyntax.Target.TASK).policy());
    }

    @Test void closedFieldsAndFullInputConsumption() {
        for (String source : List.of("with { telemetry: true, telemetry: false }",
                "with { bogus: 1 }", "with { max_parallelism: 2 }", "with {,}",
                "with { telemetry true }", "with policy(1)", "with {} {}", "with (policy", "with")) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parsePlacementPreview(source, PlacementSyntax.Target.TASK), source);
        }
    }
}
