package dev.oreslang.runtime.persistence;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The type of a state, command or event, and its only stored encoding.
 *
 * The text form is stored with event streams, so it must not change:
 * <pre>
 * int | bool | string
 * record\nbalance:int,closed:bool\n      (fields are sorted by name)
 * enum\nDeposited{amount:int}\nClosed{}\n
 * </pre>
 *
 * Encoding: int is 8 bytes and big-endian. bool is one byte, 0 or 1. string is a
 * 4-byte length and UTF-8. A record is its fields in that order. An enum is the
 * 4-byte position of the case, counted from 1, and then its fields.
 */
public final class EventSourcedTypeV1 {
    public static final EventSourcedTypeV1 INT = parse("int"), BOOL = parse("bool"), STRING = parse("string");
    public static final int MAX_BYTES = 1 << 20;
    private static final int MAX_FIELDS = 64;
    private static final int MAX_CASES = 256;
    private static final Pattern CASE = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\{(.*)}");
    private static final Pattern FIELD = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*):(int|bool|string)");

    public record Field(String name, EventSourcedTypeV1 type) {}
    /** One enum case. A record is stored as a single case with an empty name. */
    public record Case(String name, List<Field> fields) {
        public Case { fields = List.copyOf(fields); }
        public int field(String field) {
            for (int i = 0; i < fields.size(); i++) if (fields.get(i).name().equals(field)) return i;
            return -1;
        }
    }

    private final String text;
    private final List<Case> cases;

    private EventSourcedTypeV1(String text, List<Case> cases) {
        this.text = text;
        this.cases = List.copyOf(cases);
    }

    public static EventSourcedTypeV1 parse(String text) {
        if (text.equals("int") || text.equals("bool") || text.equals("string"))
            return new EventSourcedTypeV1(text, List.of());
        String[] lines = text.split("\n", -1);
        if (lines.length < 3 || !lines[lines.length - 1].isEmpty()) throw bad(text);
        List<Case> cases = new ArrayList<>();
        if (lines[0].equals("record") && lines.length == 3) cases.add(new Case("", fields(lines[1])));
        else if (lines[0].equals("enum") && lines.length - 2 <= MAX_CASES) {
            Set<String> names = new HashSet<>();
            for (int i = 1; i < lines.length - 1; i++) {
                Matcher line = CASE.matcher(lines[i]);
                if (!line.matches() || !names.add(line.group(1))) throw bad(text);
                cases.add(new Case(line.group(1), line.group(2).isEmpty() ? List.of() : fields(line.group(2))));
            }
        } else throw bad(text);
        return new EventSourcedTypeV1(text, cases);
    }

    private static List<Field> fields(String text) {
        List<Field> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (String part : text.split(",", -1)) {
            Matcher field = FIELD.matcher(part);
            if (!field.matches() || !names.add(field.group(1)) || fields.size() == MAX_FIELDS) throw bad(text);
            fields.add(new Field(field.group(1), switch (field.group(2)) {
                case "int" -> INT;
                case "bool" -> BOOL;
                default -> STRING;
            }));
        }
        return fields;
    }

    private static IllegalArgumentException bad(String text) {
        return new IllegalArgumentException("UNSUPPORTED_TYPE: " + text);
    }

    public String text() { return text; }
    public boolean isRecord() { return text.startsWith("record\n"); }
    public boolean isEnum() { return text.startsWith("enum\n"); }
    public List<Case> cases() { return cases; }
    /** Returns null if there is no such case. */
    public Case named(String name) {
        for (Case one : cases) if (one.name().equals(name)) return one;
        return null;
    }

    /** Makes a record (with an empty name) or an enum value. Fails unless exactly its fields are given. */
    public EventSourcedValueV1 value(String name, Map<String, ?> fields) {
        Case one = named(name);
        if (one == null || one.fields().size() != fields.size()) throw mismatch();
        List<Object> values = new ArrayList<>();
        for (Field field : one.fields()) {
            if (!fields.containsKey(field.name())) throw mismatch();
            values.add(fields.get(field.name()));
        }
        EventSourcedValueV1 value = new EventSourcedValueV1(name, values);
        encode(value);
        return value;
    }

    /** Reads one field of a record or enum value of this type. */
    public Object field(Object value, String field) {
        Case one = caseOf(value);
        if (one.field(field) < 0) throw mismatch();
        return ((EventSourcedValueV1) value).values().get(one.field(field));
    }

    /** True if this enum only adds cases after the older one's, so old events keep their meaning. */
    public boolean extendsType(EventSourcedTypeV1 older) {
        return text.equals(older.text) || isEnum() && older.isEnum() && text.startsWith(older.text);
    }

    public byte[] digest() { return sha256(text); }

    public static byte[] sha256(String text) { return sha256(text.getBytes(StandardCharsets.UTF_8)); }
    static byte[] sha256(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    /** Fails if the value does not have exactly this type, or is too large to store. */
    public byte[] encode(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (cases.isEmpty()) scalar(value, out);
        else {
            Case one = caseOf(value);
            if (isEnum()) out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(cases.indexOf(one) + 1).array());
            fields(one, value, out);
        }
        return out.toByteArray();
    }

    /**
     * The bytes that identify a command. They include the case and its field
     * types by name, so a changed command type cannot match an old command.
     */
    public byte[] identity(Object value) {
        if (equals(INT)) return encode(value);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (cases.isEmpty()) {
            STRING.scalar(text, out);
            scalar(value, out);
        } else {
            Case one = caseOf(value);
            StringBuilder shape = new StringBuilder(isEnum() ? "enum " : "record ").append(one.name()).append('{');
            for (Field field : one.fields()) shape.append(field.name()).append(':').append(field.type().text).append(',');
            STRING.scalar(shape.append('}').toString(), out);
            fields(one, value, out);
        }
        return out.toByteArray();
    }

    private Case caseOf(Object value) {
        Case one = value instanceof EventSourcedValueV1 data ? named(data.name()) : null;
        if (one == null || one.fields().size() != ((EventSourcedValueV1) value).values().size()) throw mismatch();
        return one;
    }

    private static void fields(Case one, Object value, ByteArrayOutputStream out) {
        for (int i = 0; i < one.fields().size(); i++)
            one.fields().get(i).type().scalar(((EventSourcedValueV1) value).values().get(i), out);
    }

    private void scalar(Object value, ByteArrayOutputStream out) {
        if (equals(INT) && value instanceof Long number)
            out.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(number).array());
        else if (equals(BOOL) && value instanceof Boolean flag) out.write(flag ? 1 : 0);
        else if (equals(STRING) && value instanceof String characters) {
            if (characters.length() > MAX_BYTES) throw new IllegalArgumentException("TOO_LARGE");
            try {
                // A strict encoder: getBytes would silently replace half of a surrogate pair.
                ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(characters));
                out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.remaining()).array());
                out.write(bytes.array(), 0, bytes.remaining());
            } catch (CharacterCodingException error) { throw new IllegalArgumentException("INVALID_STRING"); }
        } else throw mismatch();
        if (out.size() > MAX_BYTES) throw new IllegalArgumentException("TOO_LARGE");
    }

    private static IllegalArgumentException mismatch() { return new IllegalArgumentException("WRONG_TYPE"); }

    /** Fails unless the bytes are exactly one value of this type in its only encoding. */
    public Object decode(byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes);
        try {
            Object value;
            if (cases.isEmpty()) value = scalar(in);
            else {
                int position = isEnum() ? in.getInt() : 1;
                if (position < 1 || position > cases.size()) throw new IllegalStateException("UNKNOWN_CASE");
                Case one = cases.get(position - 1);
                List<Object> values = new ArrayList<>();
                for (Field field : one.fields()) values.add(field.type().scalar(in));
                value = new EventSourcedValueV1(one.name(), values);
            }
            if (in.hasRemaining()) throw corrupt();
            return value;
        } catch (java.nio.BufferUnderflowException error) { throw corrupt(); }
    }

    private Object scalar(ByteBuffer in) {
        if (equals(INT)) return in.getLong();
        if (equals(BOOL)) {
            byte flag = in.get();
            if (flag != 0 && flag != 1) throw corrupt();
            return flag == 1;
        }
        int length = in.getInt();
        if (length < 0 || length > in.remaining()) throw corrupt();
        ByteBuffer characters = in.slice(in.position(), length);
        in.position(in.position() + length);
        try { return StandardCharsets.UTF_8.newDecoder().decode(characters).toString(); }
        catch (CharacterCodingException error) { throw corrupt(); }
    }

    private static IllegalStateException corrupt() { return new IllegalStateException("CORRUPT_VALUE"); }

    @Override public boolean equals(Object other) { return other instanceof EventSourcedTypeV1 type && type.text.equals(text); }
    @Override public int hashCode() { return text.hashCode(); }
    @Override public String toString() { return text; }
}
