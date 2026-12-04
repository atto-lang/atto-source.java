package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** Compiler-host codec for already resolved source identity fields. Not a guest API. */
public final class SourceIdentityV1 {
    private SourceIdentityV1() {}
    private static final byte[] PREFIX = "atto.source-id.v1\0".getBytes(StandardCharsets.US_ASCII);
    public static final int MAX_PREIMAGE_BYTES = 1 << 20;

    public enum Domain {
        NAMED("named", "s"), NAMED_NS("named-ns", "ss"), FILE("file", "s"),
        ROUTINE("routine", "s"), TYPE("type", "s"), TRACE_SITE("trace-site", "ssccp"),
        TRACE_SITE_EXPLICIT("trace-site-explicit", "susccp"), TRACE_LABEL("trace-label", "ss"),
        TRACE_LABEL_EXPLICIT("trace-label-explicit", "ss"), TRACE_LABEL_FILE("trace-label-file", "sus");
        final String tag, schema;
        Domain(String tag, String schema) { this.tag = tag; this.schema = schema; }
    }

    private static byte[] text(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_PREIMAGE_BYTES)
            throw new IllegalArgumentException("invalid identity text");
        try {
            ByteBuffer b = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            byte[] result = new byte[b.remaining()]; b.get(result); return result;
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("invalid Unicode identity", ex);
        }
    }
    private static byte[] field(char kind, Object value) {
        return switch (kind) {
            case 's' -> { if (!(value instanceof String s)) throw invalid(); yield text(s); }
            case 'u' -> { if (!(value instanceof UUID u)) throw invalid();
                yield ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array(); }
            case 'c' -> { if (!(value instanceof Long n) || n < 1 || n > 0xffffffffL) throw invalid();
                yield ByteBuffer.allocate(4).putInt(n.intValue()).array(); }
            case 'p' -> { if (!(value instanceof long[] p) || p.length > MAX_PREIMAGE_BYTES / 4) throw invalid();
                ByteBuffer b = ByteBuffer.allocate(p.length * 4);
                for (long n : p) { if (n < 0 || n > 0xffffffffL) throw invalid(); b.putInt((int)n); }
                yield b.array(); }
            default -> throw invalid();
        };
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid source identity field"); }
    public static UUID generate(Domain domain, String packageId, Object... fields) {
        if (domain == null || fields == null || fields.length != domain.schema.length()) throw invalid();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(PREFIX);
            int total = PREFIX.length;
            total = frame(digest, total, text(domain.tag));
            total = frame(digest, total, text(packageId));
            for (int i = 0; i < fields.length; i++) total = frame(digest, total, field(domain.schema.charAt(i), fields[i]));
            byte[] hash = digest.digest();
            hash[6] = (byte)((hash[6] & 15) | 128);
            hash[8] = (byte)((hash[8] & 63) | 128);
            ByteBuffer b = ByteBuffer.wrap(hash);
            return new UUID(b.getLong(), b.getLong());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    private static int frame(MessageDigest digest, int total, byte[] field) {
        if (field.length > MAX_PREIMAGE_BYTES - total - 4) throw invalid();
        digest.update(ByteBuffer.allocate(4).putInt(field.length).array()); digest.update(field);
        return total + 4 + field.length;
    }
}
