package dev.oreslang;

import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, unit = TimeUnit.MINUTES)
final class TypedMulTrapMatrixTest {
    private static long run(String program) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, program, "typed-mul.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asLong();
        }
    }

    private static void qualify(String spelling) throws Exception {
        int values = 0, overflows = 0;
        for (var row : TypedMulTrapPlan.cases()) {
            if (!row.spelling().equals(spelling)) continue;
            assertEquals(42L, run(row.source()), row.source());
            if (row.product() == null) overflows++; else values++;
        }
        assertEquals(99, values);
        assertEquals(70, overflows);
        System.out.printf("JAVA_TYPED_MUL_TRAP_PASS spelling=%s values=%d overflows=%d%n",
                spelling, values, overflows);
    }

    @Test void ordinaryTrap() throws Exception { qualify("trap"); }
    @Test void bangTrap() throws Exception { qualify("trap!"); }

    @Test void panicRemainsTerminal() {
        String program = """
                // oreslang:checked-i64-v1
                fnc terminal(): int {
                  val Option<int> absent = None;
                  return absent.expect("explicit panic control");
                }
                pub fnc main(): int {
                  val r = trap! terminal();
                  return 42;
                }
                """;
        var failure = assertThrows(PolyglotException.class, () -> run(program));
        assertTrue(failure.getMessage().contains("explicit panic control"));
    }
}
