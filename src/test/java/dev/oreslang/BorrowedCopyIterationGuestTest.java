package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BorrowedCopyIterationGuestTest {
    private static final String SOURCE = """
            fnc sum(borrow! Array<int> input): int {
              let int total = 0;
              for (const value of input) {
                set total <- total + value;
              }
              return total;
            }
            pub fnc main(): int {
              val Array<int> values = new Array<int>();
              values.add(20);
              values.add(21);
              val int measured = sum(borrow! values);
              values.add(1);
              return measured + values.get(2);
            }
            """;

    @Test void borrowedCopyElementsAreReadWithoutParkingOrRetainingCollection() throws Exception {
        for (String source : new String[]{SOURCE, SOURCE.replace("pub fnc main", "pub susp fnc main")}) {
            assertNotNull(OresCompiler.parseAndTypeCheck(source));
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                        "borrowed-copy-iteration.atto").build()).asLong());
            }
        }
    }

    @Test void borrowedIterationCannotAcquireMutationSuspensionOrHostEffects() {
        String[][] invalid = {
                {"set total <- total + value;", "input.add(2);", "read-only"},
                {"set total <- total + value;", "stdio.stdout.write(value);", "guarded call"},
                {"fnc sum(", "susp fnc sum(", "continuation-backed callable"},
                {"of input)", "of borrow! input)", "borrowed for-of"}
        };
        for (var edit : invalid) {
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(SOURCE.replace(edit[0], edit[1])));
            assertTrue(ex.getMessage().contains(edit[2]), ex::getMessage);
        }
    }

    @Test void moveOnlyBorrowedIterationRemainsUnadmitted() {
        String source = """
                define class BoxValue as
                  pub val int value;
                end
                fnc invalid(borrow! Array<BoxValue> values): BoxValue {
                  for (const value of values) { return take! value; }
                  return new BoxValue(0);
                }
                pub fnc main(): int { return 42; }
                """;
        var ex = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(ex.getMessage().contains("borrowed for-of"), ex::getMessage);
    }
}
