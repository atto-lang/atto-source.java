package dev.oreslang.runtime;

import java.util.UUID;

/**
 * Unguessable version 4 UUIDs for HTTP transfers and request ids. Each carrier
 * draws the secure random bytes for a batch at once, so a request does not pay
 * for a generator call and its lock.
 */
final class RequestTokens {
    private static final int BATCH = 64;
    private static final ThreadLocal<RequestTokens> LOCAL = ThreadLocal.withInitial(RequestTokens::new);

    private final byte[] bytes = new byte[BATCH * 16];
    private int next = bytes.length;

    private RequestTokens() { }

    static String next() { return LOCAL.get().take(); }

    private String take() {
        if (next == bytes.length) {
            TraceParent.secureBytes(bytes);
            next = 0;
        }
        long high = word(), low = word();
        return new UUID(high & ~0xF000L | 0x4000L, low & 0x3FFFFFFFFFFFFFFFL | 0x8000000000000000L).toString();
    }

    private long word() {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = value << 8 | bytes[next] & 255;
            bytes[next++] = 0;
        }
        return value;
    }
}
