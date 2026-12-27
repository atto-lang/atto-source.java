package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Trusted host prototype, not a guest-visible API. Calls may block; use a provider worker. */
public final class SqliteFencedHostV1 implements AutoCloseable {
    static { System.loadLibrary("atto_sqlite_fenced_jni"); }
    public record Result(int gate, int store) {}
    private static final int MAX_TEXT = 4096, MAX_PAYLOAD = 1 << 20;
    private long handle;
    private SqliteFencedHostV1(long handle) { this.handle = handle; }
    private static byte[] text(String value) {
        Objects.requireNonNull(value);
        if (value.isEmpty() || value.indexOf('\0') >= 0 || value.length() > MAX_TEXT ||
            !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException("invalid text");
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TEXT) throw new IllegalArgumentException("text budget");
        return bytes;
    }
    /** The runtime authenticates identities and grants the database path before calling. */
    public static SqliteFencedHostV1 open(String path, long tenant, long actor, long epoch, long issuer, long gate) {
        if (tenant <= 0 || actor <= 0 || epoch <= 0 || issuer <= 0 || gate <= 0) throw new IllegalArgumentException("owner");
        var host = new SqliteFencedHostV1(0);
        host.handle = openNative(text(path), tenant, actor, epoch, issuer, gate);
        if (host.handle == 0) throw new IllegalStateException("owner claim failed; reconcile before retrying");
        return host;
    }
    public synchronized Result put(String id, byte[] digest, String key, long expected, byte[] payload, long count, long bytes) {
        if (handle == 0) throw new IllegalStateException("closed");
        Objects.requireNonNull(digest); Objects.requireNonNull(payload);
        if (digest.length != 32 || payload.length > MAX_PAYLOAD || expected < 0 || count <= 0 || bytes <= 0)
            throw new IllegalArgumentException("invalid mutation budget or identity");
        int packed = putNative(handle, text(id), digest.clone(), text(key), expected, payload.clone(), count, bytes);
        return new Result(packed >>> 16, packed & 0xffff);
    }
    @Override public synchronized void close() {
        if (handle != 0) {
            if (!closeNative(handle)) throw new IllegalStateException("native close failed");
            handle = 0;
        }
    }
    private static native long openNative(byte[] path, long tenant, long actor, long epoch, long issuer, long gate);
    private static native int putNative(long handle, byte[] id, byte[] digest, byte[] key, long expected, byte[] payload, long count, long bytes);
    private static native boolean closeNative(long handle);
}
