package dev.oreslang.types;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Restricted frontend ownership migration; not a runtime or AOT receipt. */
final class ChannelSendExplicitOwnershipTest {
    private static String withOwner(String body) {
        return """
                define class PayloadBox as
                  pub let String text = "payload";
                end
                fnc publish(): void {
                  val Channel<PayloadBox> values = Channel.new<PayloadBox>(1);
                  val PayloadBox value = new PayloadBox();
                  %s
                  return;
                }
                """.formatted(body);
    }

    private static void check(String source) {
        OwnershipChecker.check(Parser.parse(source));
    }

    private static void rejectImplicit(String body) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> check(withOwner(body)));
        assertTrue(error.getMessage().contains("named move-only channel payload requires an explicit ownership action"),
                error.getMessage());
    }

    @Test
    void ordinaryAndSinkFirstWritesRejectImplicitMove() {
        rejectImplicit("writech values, value;");
        rejectImplicit("values << value;");
        rejectImplicit("values << (value);");
    }

    @Test
    void immediateAndNonblockingWritesRejectImplicitMove() {
        rejectImplicit("val result = try writech values, value;");
        rejectImplicit("val pending = nb writech values, value;");
    }

    @Test
    void explicitNamedTakeStillUsesExistingMoveChecker() {
        assertDoesNotThrow(() -> check(withOwner("writech values, take! value;")));
        assertDoesNotThrow(() -> check(withOwner("values << take! value;")));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> check(withOwner("""
                        values << take! value;
                        val PayloadBox reused = value;
                        """)));
        assertTrue(error.getMessage().contains("E_MOVED"), error.getMessage());
    }

    @Test
    void scalarCopySendDoesNotConsumeSource() {
        assertDoesNotThrow(() -> check("""
                fnc publish(): void {
                  val Channel<int> values = Channel.new<int>(2);
                  val int value = 42;
                  values << value;
                  writech values, value;
                  val int result = value;
                  return;
                }
                """));
    }

    @Test
    void selectCandidatesCannotConsumeOuterOwnerDuringRegistration() {
        for (String prefix : new String[]{"select", "nb select", "try select"}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> check(withOwner(prefix + " { case writech values, take! value: { } }")));
            assertTrue(error.getMessage().contains("selected-only ownership reservation"),
                    error.getMessage());
        }
    }

    @Test
    void staticSelectCannotImplicitlyConsumeOuterOwnerOnWinningPath() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> check(withOwner("select { case writech values, value: { } }")));
        assertTrue(error.getMessage().contains("selected-only ownership reservation"),
                error.getMessage());
    }

    @Test
    void scalarSelectRemainsNonConsuming() {
        assertDoesNotThrow(() -> check("""
                fnc publish(): void {
                  val Channel<int> values = Channel.new<int>(2);
                  val int value = 42;
                  select { case writech values, value: { } }
                  val int result = value;
                  return;
                }
                """));
    }
}
