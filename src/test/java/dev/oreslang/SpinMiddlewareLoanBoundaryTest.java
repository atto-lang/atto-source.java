package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Draft regression suite for the Spin middleware blocker.
 * Prepared against Java candidate 0450e92d2a6c6f86fb574e83b72f9eef9d4b1d50.
 * NOT_EXECUTED: must compile and run in the upstream repository before adoption.
 * No production lifetime rule is changed by this test.
 */
final class SpinMiddlewareLoanBoundaryTest {
    private static final String BOX = """
            define class Box as
              pub let int value = 0;
            end
            """;

    @Test void directCaptureFreeCallbackFutureFormalIsNotAnActiveLoan() {
        // Known local-callback admission pattern from CanonicalBorrowFormalForwardingTest.
        String source = BOX + """
                suspends fnc slow(): void { return; }
                suspends fnc outer(): void {
                  val Fnc<borrow mut Box, void> callback =
                    |borrow mut s| -> void { s.value = 42; return; };
                  slow();
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test void directOwnedCallbackMutatesOnlyItsInvocationLoan() throws Exception {
        // Intended positive guest, not yet established at this compiler revision.
        String source = BOX + """
                pub routine main(): int {
                  let mut Box box = new Box();
                  val Fnc<borrow mut Box, void> callback =
                    |borrow mut s| -> void { s.value = 42; return; };
                  callback(borrow! mut box);
                  return box.value;
                }
                """;
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID,
                    source, "spin_middleware_direct_callback.atto").build()).asLong());
        }
    }

    @Test void storedCallbackSignatureCurrentRejectionCharacterization() {
        // This is a current-behavior characterization, not the desired permanent
        // rule. Replace with positive stored-callable tests only when storage
        // provenance and escape/call rules are implemented and qualified.
        String source = BOX + """
                define class Registry as
                  val Array<Fnc<bool(borrow Box)>> middleware;
                end
                """;
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("Registry.middleware"), failure::getMessage);
        assertTrue(failure.getMessage().contains("nested borrow"), failure::getMessage);
    }

    @Test void realBorrowStorageMustRemainRejected() {
        String source = """
                define class Unsafe as
                  pub let List<Option<borrow int>> hidden;
                end
                """;
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("nested borrow"), failure::getMessage);
    }

    @Test void capturedLoanMustRemainRejected() {
        String source = BOX + """
                fnc bad(): void {
                  val Box box = new Box();
                  val borrow Box loan = borrow! box;
                  val callback = || -> loan.value;
                  return;
                }
                """;
        assertNotNull(Parser.parse(source));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("closure cannot capture borrowed value"), failure::getMessage);
    }
}
