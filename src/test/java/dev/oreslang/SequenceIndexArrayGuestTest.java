package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Guest execution and dynamic bounds, complementing host helper differential. */
final class SequenceIndexArrayGuestTest {
    private static String execute(String source) throws Exception {
        OresCompiler.parseAndTypeCheckNumericProfile(source, true);
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "sequence-index-guest.atto").mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void dynamicWriteReadsBackAndPreservesOtherSlots() throws Exception {
        String source = """
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    val Array<int> slots = [11, 22, 33];
                    val int index = selector();
                    slots[index] = 42;
                    stdio.println(slots[0]);
                    stdio.println(slots[index]);
                    stdio.println(slots[2]);
                    return;
                }
                """;
        assertEquals("11\n42\n33\n", execute(source));
    }

    @Test
    void tupleReadUsesDynamicIndex() throws Exception {
        assertEquals("42\n", execute("""
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    const pair = tuple(11, 42);
                    val int index = selector();
                    stdio.println(pair[index]);
                    return;
                }
                """));
    }

    private static void reject(String index, boolean write, String diagnostic) {
        String operation = write ? "slots[index] = 42;" : "stdio.println(slots[index]);";
        String source = """
                fnc selector(): int { return %s; }
                pub fnc main(): void {
                    val Array<int> slots = [11, 22];
                    val int index = selector();
                    %s
                    return;
                }
                """.formatted(index, operation);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckNumericProfile(source, true),
                "dynamic index must reach the runtime boundary");
        var failure = assertThrows(PolyglotException.class, () -> execute(source));
        assertTrue(failure.getMessage() != null && failure.getMessage().contains(diagnostic),
                () -> "unexpected failure for " + index + " write=" + write + ": " + failure.getMessage());
    }

    @Test
    void dynamicReadAndWriteRejectNegativeAndUpperBounds() {
        for (boolean write : new boolean[]{false, true}) {
            reject("-1", write, "array/list/tuple index -1 outside length 2");
            reject("2", write, "array/list/tuple index 2 outside length 2");
        }
    }

    @Test
    void dynamicReadAndWriteRejectUnrepresentableIndices() {
        for (boolean write : new boolean[]{false, true}) {
            reject("2147483648", write, "array/list index outside supported signed 32-bit range");
            reject("4294967296", write, "array/list index outside supported signed 32-bit range");
            reject("-4294967296", write, "array/list index outside supported signed 32-bit range");
        }
        System.out.println("SEQUENCE_INDEX_GUEST_BOUNDARIES_PASS");
    }


    private static String recoverWrite(String index) throws Exception {
        return execute("""
                fnc selector(): int { return %s; }
                pub fnc main(): void {
                    val Array<int> slots = [11, 22, 33];
                    val int index = selector();
                    try {
                        slots[index] = 42;
                        stdio.println("accepted");
                    } catch (err) {
                        stdio.println("caught");
                    } finally {
                        stdio.println("finally");
                    }
                    stdio.println(slots[0]);
                    stdio.println(slots[1]);
                    stdio.println(slots[2]);
                    slots[1] = 99;
                    stdio.println(slots[0]);
                    stdio.println(slots[1]);
                    stdio.println(slots[2]);
                    return;
                }
                """.formatted(index));
    }

    @Test
    void caughtRejectedWritePreservesGuestStorageAndAllowsRecovery() throws Exception {
        for (String index : new String[]{"-1", "3", "2147483648", "4294967296", "-4294967296"}) {
            assertEquals("caught\nfinally\n11\n22\n33\n11\n99\n33\n", recoverWrite(index), index);
        }
        System.out.println("SEQUENCE_GUEST_REJECTED_WRITE_RECOVERY_PASS cases=5");
    }

    @Test
    void admittedWriteBypassesCatchAndRunsFinallyOnce() throws Exception {
        assertEquals("accepted\nfinally\n11\n42\n33\n11\n99\n33\n", recoverWrite("1"));
        System.out.println("SEQUENCE_GUEST_ACCEPTED_WRITE_RECOVERY_PASS cases=1");
    }

}
