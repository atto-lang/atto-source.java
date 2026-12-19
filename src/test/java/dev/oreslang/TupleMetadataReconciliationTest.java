package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Forward-port the unambiguous fixed-layout assertions from historical PR #532.
 * Capacity slack and the meaning of growth_policy are deliberately not frozen here.
 */
final class TupleMetadataReconciliationTest {
    private static void check(String metadata) {
        TypeChecker.check(Parser.parse("""
                pub fnc main(): void {
                  val pair: Tuple<%s>[int, string] = (7, "seven");
                  return;
                }
                """.formatted(metadata)));
    }

    @Test
    void fixedLayoutAssertionsComposeAndAreOrderIndependent() {
        assertDoesNotThrow(() -> check("size=2, inline_capacity=2, max_capacity=2, rank=1, align=64"));
        assertDoesNotThrow(() -> check("align=64, rank=1, max_capacity=2, inline_capacity=2, size=2"));
        for (int alignment : new int[]{1, 2, 4, 8, 16, 32, 64, 128}) {
            assertDoesNotThrow(() -> check("size=2, align=" + alignment));
        }
    }

    @Test
    void inconsistentMetadataIsRejectedIndependently() {
        reject("size=1", "disagrees with fixed sequence arity");
        reject("size=3", "disagrees with fixed sequence arity");
        reject("max_capacity=1", "smaller than fixed sequence arity");
        reject("inline_capacity=1", "smaller than fixed sequence arity");
        reject("inline_capacity=4, max_capacity=2", "exceeds max_capacity");
        reject("rank=2", "requires rank=1");
        reject("capacity=2", "runtime instance state");
        for (int alignment : new int[]{0, 3, 5, 6, 7, 12, 63, 65}) {
            reject("align=" + alignment, "positive power of two");
        }
    }

    private static void reject(String metadata, String diagnostic) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> check(metadata), metadata);
        assertTrue(failure.getMessage().contains(diagnostic),
                () -> metadata + ": " + failure.getMessage());
    }
}
