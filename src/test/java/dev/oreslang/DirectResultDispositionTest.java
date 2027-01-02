package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DirectResultDispositionTest {
    private static final String DECLS = """
            fnc fallible(): Result<int, String> { return Err("bad"); }
            fnc fallible_void(): Result<void, String> { return Ok(); }
            trap fnc trapped(): int { return 7; }
            fnc scalar(): int { return 42; }
            fnc ordinary_void(): void { return; }
            """;
    private static void check(String body) {
        TypeChecker.check(Parser.parse(DECLS + "\n" + body));
    }
    private static void rejects(String body) {
        var e = assertThrows(IllegalArgumentException.class, () -> check(body));
        assertTrue(e.getMessage().contains("fallible Result cannot be discarded as an expression statement"),
                e::getMessage);
    }
    @Test void rejectsDirectResult() {
        rejects("fnc bad(): void { fallible(); return; }");
    }
    @Test void rejectsResultVoid() {
        rejects("fnc bad(): void { fallible_void(); return; }");
    }
    @Test void rejectsTrapResult() {
        rejects("fnc bad(): void { trapped(); return; }");
    }
    @Test void rejectsNestedBranchStatement() {
        rejects("fnc bad(bool flag): void { if flag; then fallible(); fi return; }");
    }
    @Test void ordinaryScalarAndVoidCallsRemainAdmitted() {
        assertDoesNotThrow(() -> check("fnc good(): void { scalar(); ordinary_void(); return; }"));
    }
    @Test void explicitResultPropagationRemainsAdmitted() {
        assertDoesNotThrow(() -> check("fnc good(): Result<int, String> { return fallible(); }"));
    }
    @Test void exhaustiveMatchingRemainsAdmitted() {
        assertDoesNotThrow(() -> check("""
                fnc good(): int {
                  val Result<int, String> value = fallible();
                  match value over
                    on Ok(number) -> { return number; }
                    on Err(message) -> { return 0; }
                  end
                }
                """));
    }
    @Test void bareUnderscoreIsNotAWholeLocalBindingOrAssignment() {
        for (String statement : new String[]{"let _ = 1;", "val _ = fallible();", "const int _ = 7;"}) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> check("fnc bad(): void { " + statement + " return; }"));
            assertTrue(e.getMessage().contains("E_WILDCARD_BINDING"), e::getMessage);
        }
        var e = assertThrows(IllegalArgumentException.class,
                () -> check("fnc bad(): void { set _ <- fallible(); return; }"));
        assertTrue(e.getMessage().contains("E_WILDCARD_ASSIGNMENT"), e::getMessage);
    }
    @Test void wildcardPatternAndOrdinaryUnderscorePrefixRemainAdmitted() {
        assertDoesNotThrow(() -> check("""
                fnc good(int input): int {
                  val _ordinary = 42;
                  match input over
                    on 1 -> { return 7; }
                    on _ -> { return _ordinary; }
                  end
                }
                """));
    }
    @Test void assignmentStoresResultRatherThanDiscardingASecondOccurrence() {
        assertDoesNotThrow(() -> check("""
                fnc good(bool flag): int {
                  let mut Result<int, String> value = fallible();
                  if flag then
                    set value <- Ok(42);
                  fi
                  match value over
                    on Ok(number) -> { return number; }
                    on Err(message) -> { return 0; }
                  end
                }
                """));
    }
}
