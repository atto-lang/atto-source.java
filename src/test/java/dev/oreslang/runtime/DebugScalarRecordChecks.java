package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Standalone host test; not a compiler/guest or zero-GC receipt. */
public final class DebugScalarRecordChecks {
    private static int checks;
    private static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("expected: " + expected + "; actual: " + actual);
        checks++;
    }
    private static void rejects(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) throws Exception {
        checks = 0;
        equal("[scalar.atto:2:10] 21 * 2 = 42\n", text(DebugScalarRecord.integer("scalar.atto", 2, 10, "21 * 2", 42)));
        equal("[location.atto:2:3]\n", text(DebugScalarRecord.location("location.atto", 2, 3)));
        equal("[pkg/a.atto:1:1] test = false\n", text(DebugScalarRecord.bool("pkg/a.atto", 1, 1, "test", false)));
        equal("[a.atto:1:1] n = -9223372036854775808\n", text(DebugScalarRecord.integer("a.atto", 1, 1, "n", Long.MIN_VALUE)));
        equal("[a.atto:1:1] n = 9223372036854775807\n", text(DebugScalarRecord.integer("a.atto", 1, 1, "n", Long.MAX_VALUE)));
        equal("[a.atto:1:1] é😀\\u{a}\\u{1b}\\u{202e}\\\\ = true\n", text(DebugScalarRecord.bool("a.atto", 1, 1, "é😀\n\u001b\u202e\\", true)));
        for (String bad : Arrays.asList("", "/a.atto", "../a.atto", "a/../b.atto", "a//b", "a/", "./a", "C:\\a.atto", "a\nb", "a b", "a".repeat(513), null))
            rejects(() -> DebugScalarRecord.location(bad, 1, 1));
        rejects(() -> DebugScalarRecord.location("a.atto", 0, 1));
        rejects(() -> DebugScalarRecord.location("a.atto", 1, 0));
        rejects(() -> DebugScalarRecord.integer("a.atto", 1, 1, "", 1));
        rejects(() -> DebugScalarRecord.integer("a.atto", 1, 1, null, 1));
        rejects(() -> DebugScalarRecord.integer("a.atto", 1, 1, "\ud800", 1));
        for (String input : new String[] {"x".repeat(10000), "😀".repeat(10000), "\n".repeat(10000), "x".repeat(4000) + "😀".repeat(100)}) {
            byte[] record = DebugScalarRecord.integer("a.atto", 1, 1, input, 42);
            equal(true, record.length <= DebugScalarRecord.MAX_BYTES);
            String decoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(record)).toString();
            equal(true, decoded.endsWith("...[truncated] = 42\n"));
            equal(1L, decoded.chars().filter(c -> c == '\n').count());
        }
        System.out.println("DebugScalarRecord: " + checks + " checks passed (host only)");
    }
}
