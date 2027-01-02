package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FormattingBuiltinNamespaceOwnershipTest {

    @Test
    void builtinProcessNamespaceHasNoGuestOwnerToPin() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc show(): void {
                  stdio.stdout.write(process.descriptor.scheduler_safepoints);
                  return;
                }
                """)));
    }

    @Test
    void otherUnknownRootsStayRejected() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                fnc show(): void {
                  stdio.stdout.write(processes.descriptor.scheduler_safepoints);
                  return;
                }
                """)));
    }

    @Test
    void compatibilityMutableBorrowSpellingIsAccepted() {
        // Spec 04 and 16 keep `rt borrow mut` as a compatibility spelling.
        assertDoesNotThrow(() -> Parser.parse("""
                fnc good(): void {
                  let mut int value = 1;
                  val alias = rt borrow mut value;
                  return;
                }
                """));
    }
}
