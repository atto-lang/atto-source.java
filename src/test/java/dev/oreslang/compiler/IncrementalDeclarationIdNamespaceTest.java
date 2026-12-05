package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** Bounded namespace grammar and exact-byte parity; run with -Xss256k. */
public final class IncrementalDeclarationIdNamespaceTest {
    private static final char[] ALPHABET = {'a', 'Z', '_', '0', '.', '-'};
    private static int accepted, rejected;
    private static final MessageDigest DIGEST;
    static {
        try { DIGEST = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static void check(String scope, boolean valid) {
        byte[] encoded;
        try {
            encoded = new IncrementalDeclarationId("p@1", "namespace", scope,
                    List.of(), "function", "f", List.of()).canonical();
        } catch (IllegalArgumentException e) {
            if (valid) throw new AssertionError("rejected valid namespace length=" + scope.length(), e);
            rejected++;
            return;
        }
        if (!valid) throw new AssertionError("accepted invalid namespace length=" + scope.length());
        accepted++;
        DIGEST.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
        DIGEST.update(encoded);
    }
    private static void enumerate(String prefix, int remaining) {
        check(prefix, prefix.matches("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*"));
        if (remaining != 0) for (char c : ALPHABET) enumerate(prefix + c, remaining - 1);
    }
    public static void main(String[] args) {
        enumerate("", 6);
        for (int segments = 1; segments <= 2048; segments++) {
            String scope = "a.".repeat(segments - 1) + "a";
            check(scope, true);
            check(scope + ".", false);
        }
        check("a".repeat(4096), true);
        check("a.".repeat(2047) + "a0", true);
        check("a".repeat(4097), false);
        check("a.".repeat(2048) + "a", false);
        check("a.0", false);
        check("a..b", false);
        check("a.\u00e9", false);
        check("a.\uD801\uDC00", false);
        check("a.\u0000", false);
        check("a.\uD800", false);
        System.out.printf("DECL_ID_NAMESPACE accepted=%d rejected=%d sha256=%s%n", accepted, rejected,
                HexFormat.of().formatHex(DIGEST.digest()));
    }
}
