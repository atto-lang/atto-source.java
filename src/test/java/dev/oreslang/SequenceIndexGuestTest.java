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
final class SequenceIndexGuestTest {
    private static String execute(String source) throws Exception {
        OresCompiler.parseAndTypeCheck(source);
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "sequence-index-guest.ores").mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void dynamicWriteReadsBackAndPreservesOtherSlots() throws Exception {
        String source = """
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    let mut slots: FixedArray[int, int, int] = [11, 22, 33];
                    val int index = selector();
                    slots[index] = 42;
                    val int first = slots[0];
                    val int changed = slots[index];
                    val int last = slots[2];
                    stdio.println(first);
                    stdio.println(changed);
                    stdio.println(last);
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
        String operation = write ? "slots[index] = 42;" : "val int readback = slots[index]; stdio.println(readback);";
        String source = """
                fnc selector(): int { return %s; }
                pub fnc main(): void {
                    let mut slots: FixedArray[int, int] = [11, 22];
                    val int index = selector();
                    %s
                    return;
                }
                """.formatted(index, operation);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source),
                "dynamic index must reach the runtime boundary");
        var failure = assertThrows(PolyglotException.class, () -> execute(source));
        assertTrue(failure.getMessage() != null && failure.getMessage().contains(diagnostic),
                () -> "unexpected failure for " + index + " write=" + write + ": " + failure.getMessage());
    }

    @Test
    void directHomogeneousFixedProjectionFormatting() throws Exception {
        assertEquals("22\n", execute("""
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    let mut slots: FixedArray[int, int] = [11, 22];
                    val int index = selector();
                    stdio.println(slots[index]);
                    return;
                }
                """));
        // Dynamic heterogeneous projections remain conservatively rejected.
        assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck("""
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    let mut slots: FixedArray[int, string] = [11, "twenty-two"];
                    val int index = selector();
                    stdio.println(slots[index]);
                    return;
                }
                """));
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
}
