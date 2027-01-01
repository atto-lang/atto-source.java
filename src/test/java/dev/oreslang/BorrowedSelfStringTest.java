package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * atto-spec decisions/2026-12-31-returning-fields-from-a-borrow.md: a string or
 * scalar field is a value, so a borrowed receiver or parameter may hand it out.
 * A value that can change may not leave through a borrow.
 */
final class BorrowedSelfStringTest {
    private static void check(String result, String body) {
        OresCompiler.parseAndTypeCheck("""
                define class Inner as
                  pub let int count = 1;
                end
                define class Profile as
                  pub val String name = "Ada";
                  pub val int age = 42;
                  pub val Inner inner = new Inner();
                  pub val Array<int> scores = new Array<int>();
                  pub label(): %s { %s }
                end
                pub fnc main(): int { return 42; }
                """.formatted(result, body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return self.name;",
            "return copy! self.name;",
            "return copy!! self.name;",
            "val String s = self.name; return s;",
            "stdio.stdout.write(self.name); return self.name;"})
    void aStringLeavesABorrowAsAValue(String body) {
        assertDoesNotThrow(() -> check("String", body));
    }

    @Test void aScalarLeavesABorrowAsAValue() {
        assertDoesNotThrow(() -> check("int", "return self.age;"));
    }

    @Test void aValueThatCanChangeDoesNot() {
        assertThrows(IllegalArgumentException.class, () -> check("Inner", "return self.inner;"));
        assertThrows(IllegalArgumentException.class, () -> check("Array<int>", "return self.scores;"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"take!", "move!"})
    void aBorrowCannotEmptyTheField(String operator) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> check("String", "return " + operator + " self.name;"));
        assertTrue(error.getMessage().contains("rt take"), error.getMessage());
    }

    @Test void shareCannotReturnPlainString() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> check("String", "return share! self.name;"));
        assertTrue(error.getMessage().contains("Shared<T>"), error.getMessage());
    }

    @Test void theFieldKeepsItsValueAfterRepeatedReads() {
        String source = """
                define class Profile as
                  pub val String name = "Ada";
                  pub val int age = 42;
                  pub years(): int { return self.age; }
                  pub label(): String { return self.name; }
                end
                fnc name_of(Profile value): String { return value.name; }
                pub fnc main(): int {
                  val Profile p = new Profile();
                  val String first = p.label();
                  val String second = p.label();
                  if first == "Ada" && second == first && name_of(p) == p.name; then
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
