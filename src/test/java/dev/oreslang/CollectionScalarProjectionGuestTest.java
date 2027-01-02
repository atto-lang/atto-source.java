package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CollectionScalarProjectionGuestTest {
    private static final String SOURCE = """
            define class Row as
              pub val int amount;
            end
            define class Window as
              val mut Array<Row> rows = new Array<Row>();
              let int cursor = 0;
              pub measure(mut self)(rebind Row row): int {
                self.rows.add(take! row);
                let int total = 7;
                set total <- total + self.rows.get(self.cursor).amount;
                return total;
              }
            end
            pub fnc main(): int {
              val window = new Window();
              return window.measure(new Row(35));
            }
            """;

    @Test void immediateScalarProjectionFeedsCheckedLocalAssignment() throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(SOURCE));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42, context.eval(Source.newBuilder(OresLanguage.ID, SOURCE,
                    "collection-scalar-projection.atto").build()).asLong());
        }
    }

    @Test void borrowedElementIsNotAnOwner() {
        String source = SOURCE.replace("let int total = 7;\n    set total <- total + self.rows.get(self.cursor).amount;",
                "val stolen = take! self.rows.get(self.cursor);\n    let int total = stolen.amount;");
        var ex = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(ex.getMessage().contains("E_MOVE_UNPROVEN"), ex::getMessage);
    }
}
