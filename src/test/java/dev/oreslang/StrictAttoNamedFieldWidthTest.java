package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A field of a named record, and a name bound from an enum case, have the width
 * their declaration gives them. Mixed widths are still refused.
 */
final class StrictAttoNamedFieldWidthTest {

    private static final String TYPES = """
            define record Account as
              string owner;
              int balance;
              i32 branch;
            end
            define type Customer = Account;
            define record Bank as
              Account main;
            end
            define enum Event { Added { amount: int, branch: i32, note: string }, Reset }
            """;

    private static void check(String body) {
        OresCompiler.parseAndTypeCheckStrictAtto(TYPES + body);
    }

    private static String inAdded(String fields, String statement) {
        return "pub fnc f(Event e, int c, i32 n): int { do match e over "
                + "on Event.Added { " + fields + " } -> { " + statement + " return 1; } "
                + "on Event.Reset -> { return 3; } end }";
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pub fnc f(Account a, int c): bool { return a.balance == c; }",
            "pub fnc f(Account a, int c): bool { return c != a.balance; }",
            "pub fnc f(Account a, i32 n): bool { return a.branch == n; }",
            "pub fnc f(Account a): int { const int x = a.balance + 1; return x; }",
            "pub fnc f(Customer a, int c): bool { return a.balance == c; }",
            "pub fnc f(Bank b, int c): bool { return b.main.balance == c; }"})
    void readsTheWidthOfANamedRecordField(String program) {
        assertDoesNotThrow(() -> check(program));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (amount == c) { return 9; }",
            "const int x = amount;",
            "const int x = amount + c;"})
    void readsTheWidthOfAnEnumCaseField(String statement) {
        assertDoesNotThrow(() -> check(inAdded("amount, note", statement)));
    }

    /** A local that takes its width from a field keeps accepting values of that width. */
    @ParameterizedTest
    @ValueSource(strings = {
            "set x <- c;", "set x <- x + 1;", "set x <- 4;", "set x <- same(c);", "x += c;"})
    void assignsToALocalReadFromAField(String statement) {
        assertDoesNotThrow(() -> check(reassigned(statement)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"set x <- n;", "set x <- a.branch;"})
    void refusesAnotherWidthForALocalReadFromAField(String statement) {
        refusedForWidth(reassigned(statement));
    }

    private static String reassigned(String statement) {
        return "pub fnc same(int q): int { return q; } "
                + "pub fnc f(Account a, int c, i32 n): int { let x = a.balance; "
                + statement + " return x; }";
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pub fnc f(Account a, int c): bool { return a.branch == c; }",
            "pub fnc f(Account a, i32 n): bool { return a.balance == n; }",
            "pub fnc f(Account a): bool { return a.balance == a.branch; }",
            "pub fnc f(Account a): int { const int x = a.branch; return x; }",
            "pub fnc f(Bank b, i32 n): bool { return b.main.balance == n; }"})
    void refusesMixedWidthsOfNamedRecordFields(String program) {
        refusedForWidth(program);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (amount == n) { return 9; }",
            "if (branch == c) { return 9; }",
            "if (amount == branch) { return 9; }",
            "const int x = branch;"})
    void refusesMixedWidthsOfEnumCaseFields(String statement) {
        refusedForWidth(inAdded("amount, branch", statement));
    }

    /** The name bound by the case hides an outer name, and with it the outer width. */
    @Test
    void usesTheCaseFieldAndNotAnOuterNameOfTheSameSpelling() {
        refusedForWidth("pub fnc f(Event e, int branch, int c): int { do match e over "
                + "on Event.Added { branch } -> { if (branch == c) { return 9; } return 1; } "
                + "on _ -> { return 0; } end }");
    }

    private static void refusedForWidth(String program) {
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> check(program));
        assertTrue(refused.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                refused::getMessage);
    }
}
