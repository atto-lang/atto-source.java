package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Trusted host/server canonical receipt encoding; not guest or transport API. */
public final class SqliteReceiptV1 {
    private SqliteReceiptV1() {}
    private static final int MAX_TEXT = 4096, MAX_PAYLOAD = 1 << 20;
    private static void number(Mac mac, long value) { mac.update(ByteBuffer.allocate(8).putLong(value).array()); }
    private static void blob(Mac mac, byte[] value) { number(mac, value.length); mac.update(value); }
    private static void text(Mac mac, byte[] value) {
        Objects.requireNonNull(value);
        if (value.length == 0 || value.length > MAX_TEXT) throw new IllegalArgumentException("text length");
        for (byte b : value) if (b == 0) throw new IllegalArgumentException("NUL text");
        blob(mac, value);
    }
    /** Canonical v1 signed-positive owner/sequence domain; tickets are nonzero u64 bits. */
    public static byte[] tag(byte[] secret, byte[] stream, long tenant, long actor, long epoch, long issuer,
            long gate, long serial, byte[] operation, byte[] record, long version, byte[] digest, byte[] payload, long sequence) {
        Objects.requireNonNull(secret); Objects.requireNonNull(digest); Objects.requireNonNull(payload);
        if (secret.length != 32 || digest.length != 32 || payload.length > MAX_PAYLOAD || tenant <= 0 || actor <= 0 ||
            epoch <= 0 || issuer <= 0 || gate <= 0 || serial == 0 || version <= 0 || sequence <= 0)
            throw new IllegalArgumentException("receipt identity or size");
        try {
            Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update("AttoSQLiteReceipt/v1".getBytes(StandardCharsets.US_ASCII));
            text(mac,stream); number(mac,tenant); number(mac,actor); number(mac,epoch); number(mac,issuer);
            number(mac,gate); number(mac,serial); text(mac,operation); text(mac,record); number(mac,version);
            mac.update(digest); blob(mac,payload); number(mac,sequence); return mac.doFinal();
        } catch (GeneralSecurityException e) { throw new IllegalStateException("HMAC unavailable",e); }
    }
    /** Compare only to an independently authenticated, persisted key commitment. */
    public static byte[] keyCommitment(byte[] secret) {
        if (secret == null || secret.length != 32) throw new IllegalArgumentException("key length");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("AttoSQLiteAuthorityKey/v1\0".getBytes(StandardCharsets.US_ASCII));
            return digest.digest(secret);
        } catch (GeneralSecurityException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    public static boolean matches(byte[] expected, byte[] received) {
        return expected != null && received != null && expected.length == 32 && received.length == 32 && MessageDigest.isEqual(expected, received);
    }
}
