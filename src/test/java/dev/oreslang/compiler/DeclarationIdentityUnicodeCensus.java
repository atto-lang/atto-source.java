package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Complete scalar census against the real host metadata encoder, not compiler guest parity. */
public final class DeclarationIdentityUnicodeCensus {
    private static byte[] encode(String name) {
        return new IncrementalDeclarationId("workspace:shop", "namespace", "net.http", List.of(),
                "function", name, List.of()).canonical();
    }
    private static int[] reference(int cp) {
        if (cp <= 0x7f) return new int[]{cp};
        if (cp <= 0x7ff) return new int[]{0xc0 | cp >> 6, 0x80 | cp & 63};
        if (cp <= 0xffff) return new int[]{0xe0 | cp >> 12, 0x80 | (cp >> 6) & 63, 0x80 | cp & 63};
        return new int[]{0xf0 | cp >> 18, 0x80 | (cp >> 12) & 63, 0x80 | (cp >> 6) & 63, 0x80 | cp & 63};
    }
    private static void check(boolean condition, int cp) {
        if (!condition) throw new AssertionError("code point " + Integer.toHexString(cp));
    }
    public static void main(String[] args) throws Exception {
        byte[] baseline = encode("send");
        int prefix = baseline.length - 12;
        int accepted = 0, rejected = 0;
        int[] widths = new int[4];
        long bytes = 0;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer count = ByteBuffer.allocate(4);
        for (int cp = 0; cp <= 0x10ffff; cp++) {
            String name = new String(Character.toChars(cp));
            boolean denied = cp <= 31 || cp == 127 || cp >= 0xd800 && cp <= 0xdfff;
            byte[] actual;
            try { actual = encode(name); }
            catch (IllegalArgumentException expected) {
                check(denied, cp); rejected++; continue;
            }
            check(!denied, cp);
            int[] expected = reference(cp);
            check(actual.length == prefix + 8 + expected.length, cp);
            ByteBuffer frame = ByteBuffer.wrap(actual);
            check(frame.getInt(prefix) == expected.length, cp);
            for (int i = 0; i < expected.length; i++) check((actual[prefix + 4 + i] & 255) == expected[i], cp);
            for (int i = 0; i < prefix; i++) check(actual[i] == baseline[i], cp);
            check(frame.getInt(prefix + 4 + expected.length) == 0, cp);
            count.putInt(0, actual.length); digest.update(count.array()); digest.update(actual);
            bytes += 4L + actual.length;
            widths[expected.length - 1]++; accepted++;
        }
        check(accepted == 1112031 && rejected == 2081, -1);
        check(Arrays.equals(widths, new int[]{95,1920,61440,1048576}), -1);
        System.out.printf("accepted=%d rejected=%d bytes=%d sha256=%s%n", accepted, rejected, bytes, HexFormat.of().formatHex(digest.digest()));
    }
}
