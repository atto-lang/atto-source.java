package dev.oreslang.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Compiler-private, deterministic source-actor persistent-state codec v1.
 *
 * V1 intentionally supports only int, bool and string fields, enums of them,
 * and, inside one live upgrade, actor references. Unsupported graphs fail closed
 * rather than silently serializing JVM identities, capabilities, closures or
 * native handles. The bytes never identify an actor ({@link ActorUpgradeReferences}).
 *
 * An enum value is written by the name of its case, so two versions of a
 * program can exchange it. The caller compares their definitions.
 */
public final class SourceActorCheckpointCodecV1 {
    private static final byte[] MAGIC = "ATTOAS01".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_BYTES = 1_048_576;

    /** @param shape the cases of an {@code enum} field; null for a scalar */
    public record Field(String name, String type, EnumShape shape) {
        public Field {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("blank field name");
            if (shape == null ? !List.of("int", "bool", "string").contains(type) && !type.startsWith("ActorRef<")
                    : !type.equals("enum"))
                throw new IllegalArgumentException("unsupported actor checkpoint field type: " + type);
        }
        public Field(String name, String type) { this(name, type, null); }
        public Field(String name, EnumShape shape) { this(name, "enum", Objects.requireNonNull(shape, "shape")); }

        String kind() { return type.startsWith("ActorRef<") ? "ref" : type; }

        /** Whether any value of this field, also inside an enum, can name an actor. */
        public boolean mayHoldReference() { return mayHoldReference(new java.util.HashSet<>()); }

        private boolean mayHoldReference(java.util.Set<String> visited) {
            if (shape == null) return kind().equals("ref");
            // One visit per enum: layers of enums can name each other exponentially often.
            return visited.add(shape.name()) && shape.cases().values().stream()
                    .flatMap(each -> each.fields().stream()).anyMatch(part -> part.mayHoldReference(visited));
        }
    }

    /** An enum as the unit that reads or writes the checkpoint declares it. */
    public record EnumShape(String unitId, String name, Map<String, Case> cases,
                     Function<Map<String, Object>, Object> newRecord) { }

    /** One case: no fields, one value, or the fields of a record. */
    public record Case(int tag, boolean record, List<Field> fields) { }

    private SourceActorCheckpointCodecV1() { }

    public static String digest(String canonical) {
        Objects.requireNonNull(canonical, "canonical");
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String schemaSha256(String actorTypeName, List<Field> fields) {
        if (actorTypeName == null || actorTypeName.isBlank())
            throw new IllegalArgumentException("blank actor type");
        StringBuilder canonical = new StringBuilder("atto-source-actor-state-v1\n")
                .append(actorTypeName).append('\n');
        for (Field field : fields) {
            canonical.append(field.name()).append(':').append(field.type()).append('\n');
        }
        return digest(canonical.toString());
    }

    public static byte[] encode(List<Field> fields, Map<String, Object> values) { return encode(fields, values, null); }

    /** @param references where a live upgrade keeps actor references; null for a checkpoint that outlives it */
    public static byte[] encode(List<Field> fields, Map<String, Object> values, ActorUpgradeReferences references) {
        Objects.requireNonNull(fields, "fields");
        Objects.requireNonNull(values, "values");
        if (values.size() != fields.size())
            throw new SecurityException("source actor state contains hidden/missing fields");
        for (Field field : fields) {
            if (!values.containsKey(field.name()))
                throw new SecurityException("source actor state missing field: " + field.name());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(MAGIC);
        writeU32(out, fields.size());
        for (Field field : fields) {
            byte[] name = field.name().getBytes(StandardCharsets.UTF_8);
            if (name.length > 65_535) throw new IllegalArgumentException("actor field name too long");
            writeU16(out, name.length);
            out.writeBytes(name);
            Object value = values.get(field.name());
            writeValue(out, field, value, references);
            if (out.size() > MAX_BYTES)
                throw new IllegalArgumentException("actor checkpoint state exceeds 1 MiB");
        }
        return out.toByteArray();
    }

    /**
     * The fields a checkpoint says it has. Only {@link #decode} checks the whole
     * checkpoint, so decode it with these before using any of it. An enum field
     * is refused: its bytes name a case, not the enum's definition.
     */
    public static List<Field> fields(byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        List<Field> fields = new ArrayList<>();
        try {
            byte[] magic = new byte[MAGIC.length];
            in.get(magic);
            if (!Arrays.equals(magic, MAGIC)) throw new IllegalArgumentException("invalid source actor checkpoint magic");
            in.getInt(); // the field count, which decode compares
            while (in.hasRemaining()) {
                byte[] name = new byte[Short.toUnsignedInt(in.getShort())];
                in.get(name);
                int tag = in.get();
                if (tag == 4) throw new IllegalArgumentException("field " + strictUtf8(name)
                        + " is an enum, and a checkpoint does not hold the enum's definition");
                fields.add(new Field(strictUtf8(name), switch (tag) {
                    case 1 -> "int";
                    case 2 -> "bool";
                    case 3 -> "string";
                    default -> throw new IllegalArgumentException("unknown actor field type tag " + tag);
                }));
                int size = tag == 1 ? 8 : tag == 2 ? 1 : in.getInt();
                if (size < 0 || size > in.remaining()) throw new BufferUnderflowException();
                in.position(in.position() + size);
            }
        } catch (BufferUnderflowException truncated) {
            throw new IllegalArgumentException("truncated actor checkpoint", truncated);
        }
        return fields;
    }

    public static LinkedHashMap<String, Object> decode(List<Field> expected, byte[] bytes) { return decode(expected, bytes, null); }

    public static LinkedHashMap<String, Object> decode(List<Field> expected, byte[] bytes, ActorUpgradeReferences references) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > MAX_BYTES || bytes.length < MAGIC.length + 4)
            throw new IllegalArgumentException("invalid actor checkpoint state size");
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        for (byte wanted : MAGIC) {
            if (!in.hasRemaining() || in.get() != wanted)
                throw new IllegalArgumentException("invalid source actor checkpoint magic");
        }
        long count = Integer.toUnsignedLong(readI32(in));
        if (count != expected.size())
            throw new SecurityException("source actor checkpoint field count mismatch");
        LinkedHashMap<String, Object> restored = new LinkedHashMap<>();
        for (Field field : expected) {
            int nameSize = Short.toUnsignedInt(readI16(in));
            if (nameSize > in.remaining())
                throw new IllegalArgumentException("truncated actor field name");
            byte[] nameBytes = new byte[nameSize];
            in.get(nameBytes);
            String name = strictUtf8(nameBytes);
            if (!name.equals(field.name()))
                throw new SecurityException("source actor checkpoint field order/name mismatch");
            restored.put(field.name(), readValue(in, field, references));
        }
        if (in.hasRemaining())
            throw new SecurityException("trailing bytes in source actor checkpoint state");
        return restored;
    }

    private static void writeValue(ByteArrayOutputStream out, Field field, Object value, ActorUpgradeReferences references) {
        switch (field.kind()) {
            case "int" -> {
                out.write(1);
                writeI64(out, exactInt64(value, field.name()));
            }
            case "bool" -> {
                if (!(value instanceof Boolean flag))
                    throw new SecurityException("actor bool field has invalid runtime value: " + field.name());
                out.write(2);
                out.write(flag ? 1 : 0);
            }
            case "string" -> {
                if (!(value instanceof String text))
                    throw new SecurityException("actor string field has invalid runtime value: " + field.name());
                if (text.length() > MAX_BYTES)
                    throw new IllegalArgumentException(
                            "actor string field exceeds checkpoint byte budget: "
                                    + field.name());
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_BYTES
                        || out.size() + 5L + bytes.length > MAX_BYTES)
                    throw new IllegalArgumentException(
                            "actor string field exceeds checkpoint byte budget: "
                                    + field.name());
                out.write(3);
                writeU32(out, bytes.length);
                out.writeBytes(bytes);
            }
            case "enum" -> {
                if (!(value instanceof NominalEnumValue nominal) || !nominal.ownerUnitId().equals(field.shape().unitId())
                        || !nominal.enumName().equals(field.shape().name()))
                    throw new SecurityException("actor enum field has invalid runtime value: " + field.name());
                Case written = field.shape().cases().get(nominal.variant());
                if (written == null || written.tag() != nominal.tag())
                    throw new SecurityException("actor enum field has an unknown case: " + field.name());
                out.write(4);
                byte[] variant = nominal.variant().getBytes(StandardCharsets.UTF_8);
                if (variant.length > 65_535) throw new IllegalArgumentException("enum case name too long");
                writeU16(out, variant.length);
                out.writeBytes(variant);
                for (Field part : written.fields()) {
                    Object held = !written.record() ? nominal.payload()
                            : nominal.payload() instanceof Map<?, ?> parts ? parts.get(part.name()) : null;
                    writeValue(out, part, held, references);
                    // One value may hold another many times, so stop inside the field.
                    if (out.size() > MAX_BYTES)
                        throw new IllegalArgumentException("actor checkpoint state exceeds 1 MiB");
                }
            }
            case "ref" -> {
                if (references == null)
                    throw new IllegalArgumentException("actor field '" + field.name()
                            + "' holds an ActorRef, which cannot be stored or moved to another process or shard");
                if (!(value instanceof ActorRuntime.ActorRef<?> reference))
                    throw new SecurityException("actor reference field has no actor: " + field.name());
                out.write(5);
                writeU32(out, references.add(reference));
            }
            default -> throw new AssertionError(field.type());
        }
    }

    private static Object readValue(ByteBuffer in, Field field, ActorUpgradeReferences references) {
        if (!in.hasRemaining()) throw new IllegalArgumentException("missing actor field type tag");
        int tag = Byte.toUnsignedInt(in.get());
        return switch (field.kind()) {
            case "int" -> {
                if (tag != 1 || in.remaining() < 8)
                    throw new SecurityException("source actor int field tag/size mismatch");
                yield in.getLong();
            }
            case "bool" -> {
                if (tag != 2 || !in.hasRemaining())
                    throw new SecurityException("source actor bool field tag/size mismatch");
                int bit = Byte.toUnsignedInt(in.get());
                if (bit > 1) throw new SecurityException("invalid source actor bool encoding");
                yield bit == 1;
            }
            case "string" -> {
                if (tag != 3 || in.remaining() < 4)
                    throw new SecurityException("source actor string field tag/size mismatch");
                long length = Integer.toUnsignedLong(in.getInt());
                if (length > in.remaining())
                    throw new IllegalArgumentException("truncated source actor string");
                byte[] text = new byte[(int) length];
                in.get(text);
                yield strictUtf8(text);
            }
            case "enum" -> {
                if (tag != 4 || in.remaining() < 2)
                    throw new SecurityException("source actor enum field tag/size mismatch");
                byte[] name = new byte[Short.toUnsignedInt(readI16(in))];
                if (name.length > in.remaining()) throw new IllegalArgumentException("truncated source actor enum case");
                in.get(name);
                String variant = strictUtf8(name);
                Case read = field.shape().cases().get(variant);
                if (read == null) throw new SecurityException("source actor enum field has an unknown case");
                Map<String, Object> parts = new LinkedHashMap<>();
                for (Field part : read.fields()) parts.put(part.name(), readValue(in, part, references));
                Object payload = read.record() ? field.shape().newRecord().apply(parts)
                        : parts.isEmpty() ? null : parts.values().iterator().next();
                yield new NominalEnumValue(field.shape().unitId(), field.shape().name(), variant, read.tag(), payload);
            }
            case "ref" -> {
                if (tag != 5 || in.remaining() < 4)
                    throw new SecurityException("source actor reference field tag/size mismatch");
                if (references == null)
                    throw new SecurityException("actor checkpoint holds references outside a live upgrade");
                yield references.get(in.getInt());
            }
            default -> throw new AssertionError(field.type());
        };
    }

    private static long exactInt64(Object value, String field) {
        if (value instanceof Byte v) return v.longValue();
        if (value instanceof Short v) return v.longValue();
        if (value instanceof Integer v) return v.longValue();
        if (value instanceof Long v) return v;
        if (value instanceof BigInteger v) {
            try {
                return v.longValueExact();
            } catch (ArithmeticException overflow) {
                throw new SecurityException(
                        "actor int field exceeds signed int64 checkpoint range: " + field,
                        overflow);
            }
        }
        throw new SecurityException(
                "actor int field has non-integral runtime value: " + field);
    }

    private static String strictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException malformed) {
            throw new SecurityException(
                    "source actor checkpoint contains noncanonical UTF-8",
                    malformed);
        }
    }

    private static short readI16(ByteBuffer in) {
        if (in.remaining() < 2) throw new IllegalArgumentException("truncated actor checkpoint");
        return in.getShort();
    }

    private static int readI32(ByteBuffer in) {
        if (in.remaining() < 4) throw new IllegalArgumentException("truncated actor checkpoint");
        return in.getInt();
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static void writeU32(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static void writeI64(ByteArrayOutputStream out, long value) {
        for (int shift = 56; shift >= 0; shift -= 8)
            out.write((int) (value >>> shift) & 0xff);
    }
}
