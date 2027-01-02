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
        return execute(source, new ByteArrayOutputStream());
    }

    private static String execute(String source, ByteArrayOutputStream output) throws Exception {
        OresCompiler.parseAndTypeCheckNumericProfile(source, true);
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


    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String recoverWrite(String index) throws Exception {
        var root = java.nio.file.Path.of("contracts/sequence-write-recovery-v1");
        byte[] manifest = java.nio.file.Files.readAllBytes(root.resolve("cases.tsv"));
        assertEquals("63f6a42cdf17f9d760dc0dd5698be4f819b8e36e5f7266a7b0d77478da1434ab", sha256(manifest), "shared corpus identity");
        var lines = new String(manifest, StandardCharsets.UTF_8).lines().toList();
        assertEquals(6, lines.size());
        String[] selected = null;
        for (String line : lines) {
            String[] cells = line.split("\\|", -1);
            assertEquals(4, cells.length);
            if (cells[1].equals(index)) {
                assertNull(selected, "duplicate index");
                selected = cells;
            }
        }
        assertNotNull(selected, "missing corpus index " + index);
        byte[] source = java.nio.file.Files.readAllBytes(root.resolve(selected[0] + ".atto"));
        byte[] expected = java.nio.file.Files.readAllBytes(root.resolve(selected[0] + ".stdout"));
        assertEquals(selected[2], sha256(source), "source identity");
        assertEquals(selected[3], sha256(expected), "stdout identity");
        String actual = execute(new String(source, StandardCharsets.UTF_8));
        assertEquals(new String(expected, StandardCharsets.UTF_8), actual, selected[0]);
        return actual;
    }

    /**
     * The corpus files still expect "caught", but a bad {@code a[i]} is a panic (atto-spec chapter 17):
     * no catch sees it, and only the finally block runs. The Rust compiler's probe reads them the same way.
     */
    @Test
    void rejectedWriteIsNotCaught() throws Exception {
        for (String name : new String[]{"negative", "upper-bound", "above-i32", "wrap-positive", "wrap-negative"}) {
            String source = java.nio.file.Files.readString(
                    java.nio.file.Path.of("contracts/sequence-write-recovery-v1", name + ".atto"));
            var output = new ByteArrayOutputStream();
            var failure = assertThrows(PolyglotException.class, () -> execute(source, output), name);
            assertTrue(failure.getMessage().contains("array/list"), failure::getMessage);
            assertEquals("finally\n", output.toString(StandardCharsets.UTF_8), name);
        }
        System.out.println("SEQUENCE_GUEST_REJECTED_WRITE_PANIC_PASS cases=5");
    }

    @Test
    void admittedWriteBypassesCatchAndRunsFinallyOnce() throws Exception {
        assertEquals("accepted\nfinally\n11\n42\n33\n11\n99\n33\n", recoverWrite("1"));
        System.out.println("SEQUENCE_GUEST_ACCEPTED_WRITE_RECOVERY_PASS cases=1");
    }

}
