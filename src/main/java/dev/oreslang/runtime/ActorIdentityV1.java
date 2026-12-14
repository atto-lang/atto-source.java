package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CharacterCodingException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** OAID v1 host codec. A decoded identity is a designation, never authorization. */
public final class ActorIdentityV1 {
    private static final byte[] MAGIC = {0x4f, 0x41, 0x49, 0x44, 1};
    private static final byte[] DOMAIN = "ORESLANG_ACTOR_ID_V1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX = 1024;
    private ActorIdentityV1() {}

    public sealed interface Key permits Text, Uuid, Unsigned, Signed, Compound {}
    public record Text(String value) implements Key {}
    public record Uuid(UUID value) implements Key {}
    /** The long stores the exact unsigned 64-bit pattern, not a signed numeric value. */
    public record Unsigned(long bits) implements Key {}
    public record Signed(long value) implements Key {}
    public record Compound(List<Key> items) implements Key {
        public Compound {
            if (items == null || items.size() < 2 || items.size() > 8) throw invalid();
            items = List.copyOf(items);
        }
    }
    public record Identity(String tenant, String namespace, String actorType, Key key) {}

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid canonical OAID v1 identity");
    }
    private static byte[] utf8(String value, int max) {
        if (value == null || value.isEmpty() || value.length() > max) throw invalid();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c == 127) throw invalid();
            if (Character.isHighSurrogate(c)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) throw invalid();
            } else if (Character.isLowSurrogate(c)) throw invalid();
        }
        if (!Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw invalid();
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > max) throw invalid();
        return bytes;
    }
    private static void room(ByteBuffer b, int n) {
        if (n < 0 || n > b.remaining()) throw invalid();
    }
    private static void putText(ByteBuffer b, String value, int max) {
        byte[] bytes = utf8(value, max);
        room(b, 2 + bytes.length);
        b.putShort((short)bytes.length).put(bytes);
    }
    private static void putKey(ByteBuffer b, Key key, boolean nested) {
        if (key instanceof Text t) {
            room(b, 1); b.put((byte)1); putText(b, t.value(), 256);
        } else if (key instanceof Uuid u) {
            if (u.value() == null) throw invalid();
            room(b, 17); b.put((byte)2).putLong(u.value().getMostSignificantBits()).putLong(u.value().getLeastSignificantBits());
        } else if (key instanceof Unsigned u) {
            room(b, 9); b.put((byte)3).putLong(u.bits());
        } else if (key instanceof Signed s) {
            room(b, 9); b.put((byte)4).putLong(s.value());
        } else if (key instanceof Compound c && !nested) {
            room(b, 2); b.put((byte)5).put((byte)c.items().size());
            for (Key item : c.items()) putKey(b, item, true);
        } else throw invalid();
    }
    public static byte[] encode(Identity id) {
        if (id == null) throw invalid();
        ByteBuffer b = ByteBuffer.allocate(MAX);
        b.put(MAGIC);
        putText(b, id.tenant(), 128);
        putText(b, id.namespace(), 128);
        putText(b, id.actorType(), 128);
        putKey(b, id.key(), false);
        return Arrays.copyOf(b.array(), b.position());
    }
    private static String readText(ByteBuffer b, int max) {
        room(b, 2);
        int n = Short.toUnsignedInt(b.getShort());
        if (n == 0 || n > max) throw invalid();
        room(b, n);
        byte[] bytes = new byte[n]; b.get(bytes);
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
            if (!Arrays.equals(bytes, utf8(text, max))) throw invalid();
            return text;
        } catch (CharacterCodingException ex) { throw invalid(); }
    }
    private static Key readKey(ByteBuffer b, boolean nested) {
        room(b, 1);
        return switch (b.get()) {
            case 1 -> new Text(readText(b, 256));
            case 2 -> { room(b, 16); yield new Uuid(new UUID(b.getLong(), b.getLong())); }
            case 3 -> { room(b, 8); yield new Unsigned(b.getLong()); }
            case 4 -> { room(b, 8); yield new Signed(b.getLong()); }
            case 5 -> {
                if (nested) throw invalid();
                room(b, 1); int n = Byte.toUnsignedInt(b.get());
                if (n < 2 || n > 8) throw invalid();
                Key[] items = new Key[n];
                for (int i = 0; i < n; i++) items[i] = readKey(b, true);
                yield new Compound(List.of(items));
            }
            default -> throw invalid();
        };
    }
    public static Identity decode(byte[] input) {
        if (input == null || input.length < MAGIC.length || input.length > MAX) throw invalid();
        byte[] snapshot = input.clone();
        ByteBuffer b = ByteBuffer.wrap(snapshot);
        for (byte expected : MAGIC) if (b.get() != expected) throw invalid();
        Identity id = new Identity(readText(b, 128), readText(b, 128), readText(b, 128), readKey(b, false));
        if (b.hasRemaining() || !Arrays.equals(snapshot, encode(id))) throw invalid();
        return id;
    }
    /** Domain-separated digest of the canonical identity, not an authorization token. */
    public static byte[] digest(Identity id) {
        byte[] canonical = encode(id);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(DOMAIN);
            return md.digest(canonical);
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }
}
