package dev.oreslang.ai;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Consumer for the shared typed AI schema IR
 * ({@code atto-common-source/tools/typed-ai-schema-ir}), mirroring
 * {@code include/atto/ai/schema_ir_v1.hpp} in atto-source.forge.
 *
 * <p>A descriptor is the canonical JSON emitted by the IR crate:
 * {@code {"ir":"atto-typed-ai-schema-ir/v1","version":1,"digest":"<16 hex>",
 * "limits":{...},"fields":[{"name":"age","kind":"integer"},...]}}.
 * {@link #parse(String)} validates the shape, the reference limits,
 * field names and kinds, and recomputes the FNV-1a digest over the
 * canonical text encoding before accepting anything. Failures throw
 * {@link SchemaIrException} and never produce a partial descriptor.
 */
public final class SchemaIrDescriptor {

    public static final String IR_ID = "atto-typed-ai-schema-ir/v1";
    public static final int VERSION = 1;
    public static final int MAX_FIELDS = 32;
    public static final int MAX_NAME = 64;

    public enum Kind {
        INTEGER(0, "integer"),
        BOOLEAN(1, "boolean"),
        STRING(2, "string");

        private final int discriminant;
        private final String wireName;

        Kind(int discriminant, String wireName) {
            this.discriminant = discriminant;
            this.wireName = wireName;
        }

        public int discriminant() {
            return discriminant;
        }

        public String wireName() {
            return wireName;
        }

        static Kind fromWireName(String name) {
            for (Kind kind : values()) {
                if (kind.wireName.equals(name)) {
                    return kind;
                }
            }
            return null;
        }
    }

    public record Field(String name, Kind kind) {
        public Field {
            if (!isValidName(name)) {
                throw new SchemaIrException(SchemaIrException.Status.SCHEMA,
                        "invalid field name: " + name);
            }
            if (kind == null) {
                throw new SchemaIrException(SchemaIrException.Status.SCHEMA,
                        "field " + name + " has no kind");
            }
        }
    }

    public record Limits(long maxFields, long maxName, long maxString, long maxInput,
                         long maxPrompt, long maxChunks, long maxAttempts, long maxDeadlineMs) {
        /** Reference (trial host) ceilings shared with the spec, JS host,
         * Forge decoder and the schema IR crate. */
        public static final Limits REFERENCE =
                new Limits(32, 64, 1024, 16384, 8192, 128, 8, 60000);
    }

    private final List<Field> fields;
    private final Limits limits;
    private final String digestHex;

    private SchemaIrDescriptor(List<Field> fields, Limits limits, String digestHex) {
        this.fields = List.copyOf(fields);
        this.limits = limits;
        this.digestHex = digestHex;
    }

    public List<Field> fields() {
        return fields;
    }

    public Limits limits() {
        return limits;
    }

    public String digestHex() {
        return digestHex;
    }

    /** Lower this descriptor into a decoder plan, in declaration order. */
    public SchemaIrPlan toPlan() {
        return new SchemaIrPlan(fields);
    }

    public static boolean isValidName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME) {
            return false;
        }
        if (!isLower(name.charAt(0))) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isLower(c) && !isDigit(c) && c != '_') {
                return false;
            }
        }
        return true;
    }

    private static boolean isLower(char c) {
        return c >= 'a' && c <= 'z';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** Canonical text encoding fed to the digest; identical to the IR crate. */
    public static String canonicalBytes(List<Field> fields, int version, Limits limits) {
        StringBuilder out = new StringBuilder();
        out.append(IR_ID).append('\n');
        out.append("version=").append(version).append('\n');
        for (Field field : fields) {
            out.append(field.name().length()).append(':')
               .append(field.name()).append('=')
               .append(field.kind().discriminant()).append('\n');
        }
        out.append("limits=")
           .append(limits.maxFields()).append(',')
           .append(limits.maxName()).append(',')
           .append(limits.maxString()).append(',')
           .append(limits.maxInput()).append(',')
           .append(limits.maxPrompt()).append(',')
           .append(limits.maxChunks()).append(',')
           .append(limits.maxAttempts()).append(',')
           .append(limits.maxDeadlineMs()).append('\n');
        return out.toString();
    }

    /** FNV-1a 64 over the canonical encoding, as 16 lowercase hex digits. */
    public static String computeDigest(List<Field> fields, int version, Limits limits) {
        byte[] bytes = canonicalBytes(fields, version, limits).getBytes(StandardCharsets.UTF_8);
        long hash = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            hash ^= b & 0xffL;
            hash *= 0x100000001b3L;
        }
        String hex = Long.toHexString(hash);
        return "0".repeat(16 - hex.length()) + hex;
    }

    /** Parse and validate a canonical descriptor. */
    public static SchemaIrDescriptor parse(String json) {
        Cursor cursor = new Cursor(json);
        if (!cursor.take('{')) {
            throw syntax("expected '{'");
        }
        cursor.expectKey("ir");
        if (!cursor.stringEquals(IR_ID)) {
            throw schema("unexpected ir id");
        }
        if (!cursor.take(',')) {
            throw syntax("expected ','");
        }
        cursor.expectKey("version");
        long version = cursor.number();
        if (version != VERSION) {
            throw schema("unsupported schema IR version: " + version);
        }
        if (!cursor.take(',')) {
            throw syntax("expected ','");
        }
        cursor.expectKey("digest");
        String digest = cursor.string();
        if (digest.length() != 16 || !isLowerHex(digest)) {
            throw schema("digest must be 16 lowercase hex digits");
        }
        if (!cursor.take(',')) {
            throw syntax("expected ','");
        }
        cursor.expectKey("limits");
        if (!cursor.take('{')) {
            throw syntax("expected '{' for limits");
        }
        String[] limitKeys = {"max_fields", "max_name", "max_string", "max_input",
                              "max_prompt", "max_chunks", "max_attempts", "max_deadline_ms"};
        long[] limitValues = new long[limitKeys.length];
        for (int i = 0; i < limitKeys.length; i++) {
            cursor.expectKey(limitKeys[i]);
            limitValues[i] = cursor.number();
            if (i + 1 < limitKeys.length && !cursor.take(',')) {
                throw syntax("expected ',' in limits");
            }
        }
        if (!cursor.take('}')) {
            throw syntax("expected '}' for limits");
        }
        Limits limits = new Limits(limitValues[0], limitValues[1], limitValues[2], limitValues[3],
                limitValues[4], limitValues[5], limitValues[6], limitValues[7]);
        if (!limits.equals(Limits.REFERENCE)) {
            throw schema("limits do not match the reference ceilings");
        }
        if (!cursor.take(',')) {
            throw syntax("expected ','");
        }
        cursor.expectKey("fields");
        if (!cursor.take('[')) {
            throw syntax("expected '[' for fields");
        }
        List<Field> fields = new ArrayList<>();
        cursor.ws();
        if (cursor.peek() == ']') {
            throw schema("descriptor has no fields");
        }
        while (true) {
            if (fields.size() >= MAX_FIELDS) {
                throw schema("descriptor has more than " + MAX_FIELDS + " fields");
            }
            if (!cursor.take('{')) {
                throw syntax("expected '{' for field");
            }
            cursor.expectKey("name");
            String name = cursor.string();
            if (!isValidName(name)) {
                throw schema("invalid field name: " + name);
            }
            for (Field existing : fields) {
                if (existing.name().equals(name)) {
                    throw schema("duplicate field name: " + name);
                }
            }
            if (!cursor.take(',')) {
                throw syntax("expected ',' in field");
            }
            cursor.expectKey("kind");
            Kind kind = Kind.fromWireName(cursor.string());
            if (kind == null) {
                throw schema("unknown field kind for " + name);
            }
            if (!cursor.take('}')) {
                throw syntax("expected '}' for field");
            }
            fields.add(new Field(name, kind));
            if (!cursor.take(',')) {
                break;
            }
        }
        if (!cursor.take(']')) {
            throw syntax("expected ']' for fields");
        }
        if (!cursor.take('}')) {
            throw syntax("expected '}'");
        }
        cursor.ws();
        if (cursor.pos != json.length()) {
            throw syntax("trailing data after descriptor");
        }
        if (!computeDigest(fields, VERSION, limits).equals(digest)) {
            throw schema("digest does not match the canonical encoding");
        }
        return new SchemaIrDescriptor(fields, limits, digest);
    }

    private static boolean isLowerHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!isDigit(c) && !(c >= 'a' && c <= 'f')) {
                return false;
            }
        }
        return true;
    }

    private static SchemaIrException syntax(String message) {
        return new SchemaIrException(SchemaIrException.Status.SYNTAX, message);
    }

    private static SchemaIrException schema(String message) {
        return new SchemaIrException(SchemaIrException.Status.SCHEMA, message);
    }

    /** Strict cursor for the canonical descriptor shape. Canonical
     * descriptors contain no escapes in any string value (snake_case
     * names, hex digest, IR id); backslashes are rejected. */
    private static final class Cursor {
        private final String input;
        private int pos;

        Cursor(String input) {
            this.input = input;
        }

        char peek() {
            return pos < input.length() ? input.charAt(pos) : '\0';
        }

        void ws() {
            while (pos < input.length()
                    && (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n')) {
                pos++;
            }
        }

        boolean take(char c) {
            ws();
            if (peek() != c) {
                return false;
            }
            pos++;
            return true;
        }

        void expectKey(String key) {
            if (!take('"') || !input.regionMatches(pos, key, 0, key.length())) {
                throw syntax("expected key \"" + key + "\"");
            }
            pos += key.length();
            if (!take('"') || !take(':')) {
                throw syntax("expected ':' after key \"" + key + "\"");
            }
        }

        boolean stringEquals(String expected) {
            if (!take('"') || !input.regionMatches(pos, expected, 0, expected.length())) {
                return false;
            }
            pos += expected.length();
            return take('"');
        }

        String string() {
            if (!take('"')) {
                throw syntax("expected string");
            }
            StringBuilder out = new StringBuilder();
            while (pos < input.length() && peek() != '"') {
                char c = peek();
                if (c == '\\' || c < 0x20) {
                    throw syntax("escape or control character in string");
                }
                out.append(c);
                pos++;
            }
            if (!take('"')) {
                throw syntax("unterminated string");
            }
            return out.toString();
        }

        long number() {
            ws();
            if (!isDigit(peek())) {
                throw syntax("expected number");
            }
            long value = 0;
            while (isDigit(peek())) {
                int d = peek() - '0';
                if (value > (Long.MAX_VALUE - d) / 10) {
                    throw syntax("number out of range");
                }
                value = value * 10 + d;
                pos++;
            }
            return value;
        }
    }
}
