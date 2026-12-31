package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BorrowedSelfStringTest {
    private static void check(String body) {
        TypeChecker.check(Parser.parse("""
                define class Profile as
                  pub val String name = "Ada";
                  pub val int age = 42;
                  pub years(): int { return self.age; }
                  pub label(): String { %s }
                end
                """.formatted(body)));
    }

    @Test void explicitCopyAndScalarRead() {
        check("return copy! self.name;");
    }

    @Test void observationDoesNotRequireCopy() {
        check("stdio.stdout.write(self.name); return copy! self.name;");
    }

    @Test void implicitExtractionFails() {
        for (String body : new String[]{"return self.name;", "val String s = self.name; return s;"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> check(body));
            assertTrue(error.getMessage().contains("E_MOVE_FROM_BORROWED_FIELD"), error.getMessage());
            assertTrue(error.getMessage().contains("copy!"), error.getMessage());
        }
    }

    @Test void transferCannotReplaceCopy() {
        for (String op : new String[]{"take!", "move!"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> check("return " + op + " self.name;"));
            assertTrue(error.getMessage().contains("rt take"), error.getMessage());
        }
    }

    @Test void shareCannotReturnPlainString() {
        var error = assertThrows(IllegalArgumentException.class, () -> check("return share! self.name;"));
        assertTrue(error.getMessage().contains("Shared<T>"), error.getMessage());
    }

    @Test void copiedStringSurvivesRepeatedGetterCalls() {
        String source = """
                define class Profile as
                  pub val String name = "Ada";
                  pub val int age = 42;
                  pub years(): int { return self.age; }
                  pub label(): String { return copy! self.name; }
                end
                pub fnc main(): int {
                  val Profile p = new Profile();
                  val String first = p.label();
                  val String second = p.label();
                  if first == "Ada" && second == first; then
                    return p.years();
                  fi
                  return 0;
                }
                """;
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            assertEquals(42, context.eval(OresLanguage.ID, source).asInt());
        }
    }
}
