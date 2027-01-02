package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Ownership operators are written at the call, never on a parameter (atto-spec, decision of 2026-12-31). */
final class SignatureOperatorTest {
    private static final String ITEM = "define class Item as pub let int x = 1; end\n";

    private static String refusal(String source) {
        return assertThrows(IllegalArgumentException.class, () -> Parser.parse(ITEM + source), source).getMessage();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "borrow!|write `T x`", "borrow! mut|write `mut T x`", "take!|write `rebind T x`", "move!|write `rebind T x`",
            "share!|write `Shared<T> x`", "copy!|write `T x` and copy at the call"})
    void theMessageNamesTheFormToWrite(String operator, String instead) {
        for (String parameter : List.of(operator + " Item item", "item: " + operator + " Item",
                "int first, " + operator + " Item item")) {
            String message = refusal("fnc f(" + parameter + "): int { return 1; }");
            assertTrue(message.contains("E_SIGNATURE: " + operator + " belongs at the call"), message);
            assertTrue(message.contains(instead), message);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "define class Keeper as val int n; constructor(take! int n) { self.n = n; } end",
            "define class Reader as val int n = 1; read(self, borrow! Item item): int { return 1; } end",
            "fnc generic<T>(take! T value): int { return 1; }",
            "define interface Sink as put(take! Item item): void; end",
            "fnc rebound(rebind take! Item item): int { return 1; }",
    })
    void everyDeclarationFollowsTheRule(String source) {
        assertTrue(refusal(source).contains("E_SIGNATURE"), source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"borrow!", "borrow! mut", "take!", "move!", "share!", "copy!", "copy!!"})
    void lambdaAndCallableTypesRejectCallOperators(String operator) {
        for (String declaration : List.of(
                "fnc f(): int { val read = |%s Item x| -> x.x; return 1; }",
                "fnc f(): int { val read = |x: %s Item| -> x.x; return 1; }",
                "fnc f(fnc(int, %s Item) => int callback): int { return 1; }",
                "fnc f(Fnc<int, (%s Item)> callback): int { return 1; }",
                "fnc f(Fnc<int, (|%s Item|)> callback): int { return 1; }")) {
            String message = refusal(declaration.formatted(operator));
            assertTrue(message.contains("E_SIGNATURE"), message);
        }
    }

    @Test void theReplacementsAndTheCallSiteOperatorsAreAccepted() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(ITEM + """
                fnc read(Item item): int { return item.x; }
                fnc write(mut Item item): void { set item.x <- 2; return; }
                fnc keep(rebind Item item): Item { return take! item; }
                fnc main(): int {
                  let mut Item a = new Item();
                  write(borrow! mut a);
                  val n = read(borrow! a);
                  val kept = keep(take! a);
                  return n + kept.x;
                }
                """)));
    }
}
