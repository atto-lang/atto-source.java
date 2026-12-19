package dev.oreslang.compiler;

import dev.oreslang.OresLanguage;
import dev.oreslang.nodes.OresEvalRootNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ScalarDeferFrameAdmissionV1Test {
    private static final String GUEST = """
            pub fnc main(): int {
                defer (|int value| -> || -> { stdio.println(value); })(5);
                defer (|int value| -> || -> { stdio.println(value); })(7);
                return 42;
            }
            """;

    @Test
    void checkedSourceProducesDistinctLogicalCaptureSlotsAndLifoOrder() {
        var plan = OresCompiler.elaborateScalarDeferFrameV1(GUEST, 16);
        assertEquals(42L, plan.returnValue());
        assertEquals(16, plan.stackBytes());
        assertEquals(List.of(1,0), plan.cleanupOrder());
        assertEquals(List.of(
                new ScalarDeferFrameAdmissionV1.CaptureSlot(0,5,0,8,8),
                new ScalarDeferFrameAdmissionV1.CaptureSlot(1,7,8,8,8)), plan.captures());
        assertTrue(plan.reachableStates() > 5);
    }

    @Test
    void exactSameSourceRunsThroughCurrentGuestEvaluator() throws Exception {
        var out = new ByteArrayOutputStream();
        var plan = OresCompiler.elaborateScalarDeferFrameV1(GUEST, 16);
        try (var ctx = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            var result = ctx.parse(Source.newBuilder(OresLanguage.ID, GUEST, "scalar-defer-frame.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build())
                    .execute(OresEvalRootNode.INVOKE_PUBLIC_COMMAND, "main");
            assertEquals(plan.returnValue(), result.asLong());
            assertEquals("7\n5\n", out.toString(StandardCharsets.UTF_8));
        }
        // This proves behavioral agreement for the admitted source, not
        // that the existing evaluator physically uses the proposed slots.
    }

    @Test
    void unsupportedSourceAndBudgetNeverFallBackToHeap() {
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.elaborateScalarDeferFrameV1(GUEST, 15));
        for (String source : List.of(
                GUEST.replace(")(5)", ")(2+3)"),
                GUEST.replace("stdio.println(value)", "stdio.println(99)"),
                GUEST.replace("pub fnc", "pub async fnc"),
                "pub fnc main(): int { return 42; }")) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.elaborateScalarDeferFrameV1(source, 64), source);
        }
    }
}
