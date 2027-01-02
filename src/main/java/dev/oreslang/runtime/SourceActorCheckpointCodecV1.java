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
 * V1 intentionally supports only int, bool, double and string fields, enums of
 * them, arrays, and, inside one live upgrade, actor references. Unsupported graphs
 * fail closed rather than silently serializing JVM identities, capabilities,
 * closures or native handles. The bytes never identify an actor ({@link
 * ActorUpgradeReferences}).
 *
 * An {@code Array} is a list of its elements here, and an {@code InvertedArray} a
 * map from each column's name to the list of its elements. Elements are scalars, or
 * enums whose cases hold nothing. The bytes are those of atto-source.llvm
 * (AttoSavedActorStateV1.hpp).
 *
 * An enum value is written by the name of its case, so two versions of a
 * program can exchange it. The caller compares their definitions.
 */
public final class SourceActorCheckpointCodecV1 {
    private static final byte[] MAGIC = "ATTOAS01".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_BYTES = 1_048_576;
    /** The state of a running actor moves inside one process and is not stored. */
    private static final int MAX_LIVE_BYTES = ActorRuntime.MAX_SOURCE_CHECKPOINT_BYTES;

    /**
     * @param shape   the cases of an {@code enum} field; null for another type
     * @param columns the one column of an {@code Array}, or those of an {@code InvertedArray}
     *                sorted by name; null for another type
     */
    public record Field(String name, String type, EnumShape shape, List<Field> columns) {
        public Field {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("blank field name");
            if (columns != null) {
                columns = List.copyOf(columns);
                if (shape != null || columns.isEmpty() || !type.equals("Array") && !type.startsWith("InvertedArray<")
                        || type.equals("Array") && columns.size() != 1 || !columns.stream().allMatch(Field::isElement))
                    throw new IllegalArgumentException("unsupported actor checkpoint array: " + name);
            } else if (shape == null ? !List.of("int", "bool", "double", "string").contains(type) && !type.startsWith("ActorRef<")
                    : !type.equals("enum"))
                throw new IllegalArgumentException("unsupported actor checkpoint field type: " + type);
        }
        public Field(String name, String type) { this(name, type, null, null); }
        public Field(String name, EnumShape shape) { this(name, "enum", Objects.requireNonNull(shape, "shape"), null); }

        public static Field array(String name, Field element) { return new Field(name, "Array", null, List.of(element)); }

        public static Field inverted(String name, String className, List<Field> columns) {
            return new Field(name, "InvertedArray<" + className + ">", null,
                    columns.stream().sorted(java.util.Comparator.comparing(Field::name)).toList());
        }

        private boolean isElement() {
            return columns == null && !kind().equals("ref")
                    && (shape == null || shape.cases().values().stream().allMatch(each -> each.fields().isEmpty()));
        }

        /** The value of an array without elements. */
        public Object empty() {
            if (type.equals("Array")) return List.of();
            Map<String, Object> none = new LinkedHashMap<>();
            for (Field column : columns) none.put(column.name(), List.of());
            return none;
        }

        String kind() {
            return columns != null ? type.equals("Array") ? "array" : "inverted" : type.startsWith("ActorRef<") ? "ref" : type;
        }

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
        int most = references == null ? MAX_BYTES : MAX_LIVE_BYTES;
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
            if (out.size() > most)
                throw tooLarge(most);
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
                if (tag == 7) throw new IllegalArgumentException("field " + strictUtf8(name)
                        + " is an InvertedArray, and a checkpoint does not hold the definition of its class");
                if (tag == 6) {
                    Field element = new Field("element", scalarOf(in.get()));
                    int count = in.getInt();
                    if (count < 0 || count > in.remaining()) throw new BufferUnderflowException();
                    for (int i = 0; i < count; i++) skipScalar(in, element.type());
                    fields.add(Field.array(strictUtf8(name), element));
                    continue;
                }
                fields.add(new Field(strictUtf8(name), scalarOf(tag)));
                skipScalar(in, scalarOf(tag));
            }
        } catch (BufferUnderflowException truncated) {
            throw new IllegalArgumentException("truncated actor checkpoint", truncated);
        }
        return fields;
    }

    private static String scalarOf(int tag) {
        return switch (tag) {
            case 1 -> "int";
            case 2 -> "bool";
            case 3 -> "string";
            case 8 -> "double";
            default -> throw new IllegalArgumentException("unknown actor field type tag " + tag);
        };
    }

    private static void skipScalar(ByteBuffer in, String type) {
        int size = type.equals("bool") ? 1 : type.equals("string") ? in.getInt() : 8;
        if (size < 0 || size > in.remaining()) throw new BufferUnderflowException();
        in.position(in.position() + size);
    }

    public static LinkedHashMap<String, Object> decode(List<Field> expected, byte[] bytes) { return decode(expected, bytes, null); }

    public static LinkedHashMap<String, Object> decode(List<Field> expected, byte[] bytes, ActorUpgradeReferences references) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > (references == null ? MAX_BYTES : MAX_LIVE_BYTES) || bytes.length < MAGIC.length + 4)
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

    private static IllegalArgumentException tooLarge(int most) {
        return new IllegalArgumentException("actor checkpoint state exceeds " + (most >> 20) + " MiB");
    }

    /** The number before a value or a column. */
    private static int tag(Field field) {
        return switch (field.kind()) {
            case "int" -> 1;
            case "bool" -> 2;
            case "string" -> 3;
            case "enum" -> 4;
            case "ref" -> 5;
            case "array" -> 6;
            case "inverted" -> 7;
            case "double" -> 8;
            default -> throw new AssertionError(field.type());
        };
    }

    /** The bytes of one element, or the least of a text, which has its length before it. */
    private static int width(Field element) {
        return switch (element.kind()) {
            case "bool" -> 1;
            case "enum" -> 2;
            case "string" -> 4;
            default -> 8;
        };
    }

    private static void writeName(ByteArrayOutputStream out, String text) {
        byte[] name = text.getBytes(StandardCharsets.UTF_8);
        if (name.length > 65_535) throw new IllegalArgumentException("name too long: " + text);
        writeU16(out, name.length);
        out.writeBytes(name);
    }

    private static String readName(ByteBuffer in) {
        byte[] name = new byte[Short.toUnsignedInt(readI16(in))];
        if (name.length > in.remaining()) throw new IllegalArgumentException("truncated name in an actor checkpoint");
        in.get(name);
        return strictUtf8(name);
    }

    private static void writeArray(ByteArrayOutputStream out, Field field, Object value, int most) {
        boolean inverted = field.kind().equals("inverted");
        out.write(tag(field));
        if (inverted) writeU16(out, field.columns().size());
        int rows = -1;
        for (Field column : field.columns()) {
            Object held = !inverted ? value : value instanceof Map<?, ?> columns ? columns.get(column.name()) : null;
            if (!(held instanceof List<?> items) || rows >= 0 && items.size() != rows)
                throw new SecurityException("actor array field has invalid runtime value: " + field.name());
            rows = items.size();
            if (inverted) writeName(out, column.name());
            out.write(tag(column));
            if (out.size() + (long) rows * width(column) > most)
                throw tooLarge(most);
            writeU32(out, rows);
            List<String> cases = column.shape() == null ? null : List.copyOf(column.shape().cases().keySet());
            if (cases != null) {
                writeU16(out, cases.size());
                for (String name : cases) writeName(out, name);
            }
            for (Object item : items) {
                switch (column.kind()) {
                    case "int" -> writeI64(out, exactInt64(item, field.name()));
                    case "double" -> writeI64(out, realBits(item, field.name()));
                    case "bool" -> {
                        if (!(item instanceof Boolean flag))
                            throw new SecurityException("actor bool array has invalid runtime value: " + field.name());
                        out.write(flag ? 1 : 0);
                    }
                    case "string" -> {
                        if (!(item instanceof String text))
                            throw new SecurityException("actor String array has invalid runtime value: " + field.name());
                        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                        if (out.size() + 4L + bytes.length > most)
                            throw tooLarge(most);
                        writeU32(out, bytes.length);
                        out.writeBytes(bytes);
                    }
                    default -> {
                        if (!(item instanceof NominalEnumValue nominal) || !nominal.ownerUnitId().equals(column.shape().unitId())
                                || !nominal.enumName().equals(column.shape().name()) || !cases.contains(nominal.variant()))
                            throw new SecurityException("actor enum array has invalid runtime value: " + field.name());
                        writeU16(out, cases.indexOf(nominal.variant()));
                    }
                }
            }
        }
    }

    private static Object readArray(ByteBuffer in, Field field) {
        boolean inverted = field.kind().equals("inverted");
        if (inverted && Short.toUnsignedInt(readI16(in)) != field.columns().size())
            throw new SecurityException("source actor InvertedArray has other columns");
        Map<String, Object> columns = new LinkedHashMap<>();
        int rows = -1;
        for (Field column : field.columns()) {
            if (inverted && !readName(in).equals(column.name()))
                throw new SecurityException("source actor InvertedArray has other columns");
            if (in.remaining() < 5 || in.get() != tag(column))
                throw new SecurityException("source actor array tag mismatch");
            long count = Integer.toUnsignedLong(in.getInt());
            if (rows >= 0 && count != rows) throw new SecurityException("columns of an InvertedArray differ in length");
            List<NominalEnumValue> cases = new ArrayList<>();
            if (column.shape() != null) {
                if (Short.toUnsignedInt(readI16(in)) != column.shape().cases().size())
                    throw new SecurityException("source actor enum array has other cases");
                for (Map.Entry<String, Case> each : column.shape().cases().entrySet()) {
                    if (!readName(in).equals(each.getKey())) throw new SecurityException("source actor enum array has other cases");
                    cases.add(new NominalEnumValue(column.shape().unitId(), column.shape().name(), each.getKey(), each.getValue().tag(), null));
                }
            }
            if (count > in.remaining() / width(column)) throw new IllegalArgumentException("truncated source actor array");
            rows = (int) count;
            List<Object> items = new ArrayList<>(rows);
            for (int i = 0; i < rows; i++) {
                if (in.remaining() < width(column)) throw new IllegalArgumentException("truncated source actor array");
                items.add(switch (column.kind()) {
                    case "int" -> in.getLong();
                    case "double" -> Double.longBitsToDouble(in.getLong());
                    case "bool" -> {
                        int bit = in.get();
                        if (bit != 0 && bit != 1) throw new SecurityException("invalid source actor bool encoding");
                        yield bit == 1;
                    }
                    case "string" -> {
                        int length = in.getInt();
                        if (length < 0 || length > in.remaining()) throw new IllegalArgumentException("truncated source actor string");
                        byte[] text = new byte[length];
                        in.get(text);
                        yield strictUtf8(text);
                    }
                    default -> {
                        int at = Short.toUnsignedInt(in.getShort());
                        if (at >= cases.size()) throw new SecurityException("source actor enum array has an unknown case");
                        yield cases.get(at);
                    }
                });
            }
            if (!inverted) return items;
            columns.put(column.name(), items);
        }
        return columns;
    }

    private static long realBits(Object value, String field) {
        if (value instanceof Double real) return Double.doubleToRawLongBits(real);
        throw new SecurityException("actor double field has invalid runtime value: " + field);
    }

    private static void writeValue(ByteArrayOutputStream out, Field field, Object value, ActorUpgradeReferences references) {
        int most = references == null ? MAX_BYTES : MAX_LIVE_BYTES;
        switch (field.kind()) {
            case "array", "inverted" -> writeArray(out, field, value, most);
            case "double" -> {
                out.write(8);
                writeI64(out, realBits(value, field.name()));
            }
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
                if (text.length() > most)
                    throw new IllegalArgumentException(
                            "actor string field exceeds checkpoint byte budget: "
                                    + field.name());
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > most
                        || out.size() + 5L + bytes.length > most)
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
                    if (out.size() > most)
                        throw tooLarge(most);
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
            case "array", "inverted" -> {
                if (tag != tag(field)) throw new SecurityException("source actor array field tag mismatch");
                yield readArray(in, field);
            }
            case "double" -> {
                if (tag != 8 || in.remaining() < 8)
                    throw new SecurityException("source actor double field tag/size mismatch");
                yield Double.longBitsToDouble(in.getLong());
            }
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
