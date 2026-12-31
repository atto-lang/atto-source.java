package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration candidate for the two currently implemented semantic negatives.
 * No LRU-private source is copied here. A passing JUnit suite proves parser/
 * ownership admission on this exact Java tree, not actor critical lowering,
 * native AOT, cross-backend parity, or the other two proposed diagnostics.
 */
final class AttoNegativeDiagnosticsAdmissionTest {
    @TempDir Path temp;

    private static void rejectCritical(String source) {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class, () -> Parser.parse(source), source);
        assertTrue(failure.getMessage().contains("E_CALLABLE_MODIFIERS"),
                failure::toString);
        assertTrue(failure.getMessage().contains("critical suspends callable is forbidden"),
                failure::toString);
    }

    @Test
    void criticalAndSuspendsCallableOrdersRemainDenied() {
        for (String source : java.util.List.of(
                "critical suspends fnc work(): void { return; }",
                "suspends critical fnc work(): void { return; }",
                "pub critical suspends routine work(): void { return; }",
                "pub suspends critical routine work(): void { return; }")) {
            rejectCritical(source);
        }
    }

    @Test
    void lruShapedCriticalMethodIsRejectedBeforeAnyGuestExecution() {
        rejectCritical("""
                define pub class InvalidCriticalCache as
                  pub critical suspends fnc get() -> int {
                    return 1;
                  }
                end
                """);
    }

    @Test
    void explicitAttoEntryUsesSameDiagnosticNotLegacySourceEscape() throws Exception {
        Path entry = temp.resolve("invalid.atto");
        Files.writeString(entry, """
                pub critical suspends fnc main(): void {
                  return;
                }
                """);
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry));
        assertTrue(failure.getMessage().contains("E_CALLABLE_MODIFIERS"),
                failure::toString);
    }

    private static void rejectMoveOnlyShare(String source) {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse(source)), source);
        assertTrue(failure.getMessage().contains("E_SHARE_ALIAS"),
                failure::toString);
        assertTrue(failure.getMessage().contains("immutable payload and unique owner"),
                failure::toString);
    }

    @Test
    void ownedMutableArrayAndInlineConstructionCannotBeShared() {
        rejectMoveOnlyShare("""
                pub fnc work(): void {
                  let mut Array<int> slots = new Array<int>();
                  let alias = rt share slots;
                  return;
                }
                """);
        rejectMoveOnlyShare("""
                pub fnc work(): void {
                  let alias = rt share new Array<int>();
                  return;
                }
                """);
    }

    @Test
    void scalarShareIsDeniedWithoutASharedOwner() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse("""
                        pub fnc work(): void {
                          let int value = 42;
                          let int alias = rt share value;
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("requires Shared<T>"), failure::toString);
    }

    @Test
    void unloweredCriticalCallableDoesNotBecomeSynchronousCallable() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> Parser.parse("pub critical fnc work(): void { return; }"));
        assertTrue(failure.getMessage().contains(
                "E_CRITICAL_UNSUPPORTED"),
                failure::toString);
        assertFalse(failure.getMessage().contains("E_CALLABLE_MODIFIERS"));
    }
}
