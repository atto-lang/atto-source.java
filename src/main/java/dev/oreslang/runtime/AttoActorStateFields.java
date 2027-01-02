package dev.oreslang.runtime;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * The ordinary fields of one source actor. Numbers, bools, text and values made
 * of them (enums, tuples, options, results, records) live in its own 32-bit
 * native heap (atto-spec chapter 27 section 1), not in a Java map. A field that
 * holds an object keeps a Java reference, and does not move its neighbours out
 * of the heap.
 *
 * <p>Layout: a bitmap of initialized heap fields, one bit each in as many
 * little-endian 8-byte words as needed, then one word per heap field in
 * declaration order, as on the LLVM and .NET backends. A text field's word is
 * its length and its characters have their own region; {@link
 * AttoSealedStateCells} describes both. A VALUE field is stored the same way,
 * as the bytes its {@link ValueCodec} wrote, or as the word -1 when the codec
 * refused it: then the field keeps a Java reference, like an OBJECT field. All of it is charged to the actor's heap
 * budget, readable only during its own turn, freed by {@link #close()} after an
 * upgrade, and otherwise freed with the actor.</p>
 *
 * <p>The key set is fixed. Values are {@code Long} for int, {@code Boolean} for
 * bool, {@code Double} for float, {@code String} for text, or the caller's
 * "uninitialized" sentinel; a heap field refuses anything else. A VALUE field
 * gives back an equal value, not the same Java object.</p>
 */
public final class AttoActorStateFields extends AbstractMap<String, Object>
        implements AutoCloseable, AttoActorStateSteps {
    /** Fields that all hold Java references, or a host without actor heaps. */
    private static final class Managed extends LinkedHashMap<String, Object> implements AttoActorStateSteps {
        private StepUndo undo;
        private LinkedHashMap<String, Object> committed;

        @Override public Object put(String key, Object value) {
            if (undo != null) {
                if (committed == null) committed = new LinkedHashMap<>(this);
                undo.adopt(value);
            }
            return super.put(key, value);
        }
        @Override public void trackSteps(StepUndo undo) {
            this.undo = undo;
            values().forEach(undo::adopt);
        }
        @Override public boolean stepChanged() { return committed != null; }
        @Override public void commitStep() { committed = null; }
        @Override public void rollbackStep() {
            if (committed != null) for (var field : committed.entrySet()) super.put(field.getKey(), field.getValue());
            committed = null;
        }
    }

    /** Only a bound for the length arithmetic. The actor's heap budget refuses far earlier. */
    private static final int MAX_TEXT_CHARS = 1 << 28;

    private static final long HELD_AS_OBJECT = -1;

    /** OBJECT is any type this layout cannot hold. */
    public enum Kind { INT, BOOL, FLOAT, TEXT, VALUE, OBJECT }

    /** Writes a value without identity as bytes, and makes an equal one from them. */
    public interface ValueCodec {
        /** Null if the value reaches an object, which has identity or is mutable. */
        byte[] encode(Object value);
        Object decode(byte[] bytes);
    }

    private final String[] names;
    private final Kind[] kinds;
    private final Object uninitialized;
    /** Position among the heap fields, or -1 for an OBJECT field. */
    private final int[] heapIndex;
    private final int bitmapWords;
    private final AttoSealedStateCells cells;
    private final ValueCodec codec;
    /** By field index: values of the OBJECT fields, and VALUE fields held as objects. */
    private final Object[] objects;
    /** {@link #objects} before the running step first changed it, or null. */
    private Object[] committedObjects;
    private StepUndo undo;

    private AttoActorStateFields(ActorNativeArena heap, String[] names, Kind[] kinds, Object uninitialized,
            ValueCodec codec) {
        this.codec = codec;
        this.names = names;
        this.kinds = kinds;
        this.uninitialized = uninitialized;
        heapIndex = new int[names.length];
        objects = new Object[names.length];
        int heapFields = 0;
        for (int i = 0; i < names.length; i++) {
            heapIndex[i] = kinds[i] == Kind.OBJECT ? -1 : heapFields++;
            objects[i] = uninitialized;
        }
        bitmapWords = (heapFields + Long.SIZE - 1) / Long.SIZE;
        Object[] zeros = new Object[bitmapWords + heapFields];
        java.util.Arrays.fill(zeros, 0L);
        cells = new AttoSealedStateCells(heap, zeros, MAX_TEXT_CHARS);
    }

    /**
     * Storage for a new actor state, every field uninitialized. An actor with
     * only OBJECT fields keeps a Java map, as does a host without the native
     * library or without an actor heap. A heap budget refusal is not a
     * fallback: it throws.
     */
    public static Map<String, Object> create(
            ActorRuntime.ActorContext<?> context, List<String> names, List<Kind> kinds, Object uninitialized,
            ValueCodec codec) {
        if (kinds.contains(Kind.VALUE)) Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(uninitialized, "uninitialized");
        if (names.size() != kinds.size()) throw new IllegalArgumentException("field names and kinds differ");
        if (kinds.stream().anyMatch(kind -> kind != Kind.OBJECT)) {
            try {
                return new AttoActorStateFields(
                        context.heap(), names.toArray(String[]::new), kinds.toArray(Kind[]::new), uninitialized, codec);
            } catch (UnsupportedOperationException | UnsatisfiedLinkError unavailable) {
                // No actor heap in this host; the managed map below is equivalent.
            }
        }
        Managed managed = new Managed();
        for (String name : names) managed.put(name, uninitialized);
        return managed;
    }

    @Override public void trackSteps(StepUndo undo) {
        cells.trackSteps();
        this.undo = undo;
        for (Object held : objects) undo.adopt(held);
    }

    @Override public boolean stepChanged() { return cells.stepChanged() || committedObjects != null; }

    @Override public void commitStep() {
        cells.commitStep();
        committedObjects = null;
    }

    @Override public void rollbackStep() {
        cells.rollbackStep();
        if (committedObjects != null) System.arraycopy(committedObjects, 0, objects, 0, objects.length);
        committedObjects = null;
    }

    private void setObject(int index, Object value) {
        if (objects[index] == value) return;
        if (undo != null) {
            if (committedObjects == null) committedObjects = objects.clone();
            undo.adopt(value);
        }
        objects[index] = value;
    }

    private int indexOf(Object key) {
        for (int i = 0; i < names.length; i++) if (names[i].equals(key)) return i;
        return -1;
    }

    private Object load(int index) {
        int slot = heapIndex[index];
        if (slot < 0) {
            if (cells.closed()) throw new IllegalStateException("actor state fields are closed");
            return objects[index];
        }
        if ((cells.readInt(slot / Long.SIZE) & (1L << slot)) == 0) return uninitialized;
        int cell = bitmapWords + slot;
        return switch (kinds[index]) {
            case INT -> cells.readInt(cell);
            case BOOL -> cells.readBool(cell);
            case FLOAT -> Double.longBitsToDouble(cells.readInt(cell));
            case TEXT -> cells.readText(cell);
            case VALUE -> cells.readInt(cell) == HELD_AS_OBJECT ? objects[index] : codec.decode(cells.readBytes(cell));
            case OBJECT -> throw new AssertionError();
        };
    }

    @Override public int size() { return names.length; }
    @Override public boolean containsKey(Object key) { return indexOf(key) >= 0; }

    @Override public Object get(Object key) {
        int index = indexOf(key);
        return index < 0 ? null : load(index);
    }

    /** Always null: no caller needs the old value, and reading one back can cost a copy of it. */
    @Override public Object put(String key, Object value) {
        int index = indexOf(key);
        if (index < 0) throw new IllegalArgumentException("unknown actor state field " + key);
        int slot = heapIndex[index];
        if (slot < 0) {
            if (cells.closed()) throw new IllegalStateException("actor state fields are closed");
            setObject(index, value);
            return null;
        }
        int cell = bitmapWords + slot;
        Kind kind = kinds[index];
        if (kind == Kind.INT && (value instanceof Long || value instanceof Integer)) {
            cells.writeInt(cell, ((Number) value).longValue());
        } else if (kind == Kind.BOOL && value instanceof Boolean flag) {
            cells.writeInt(cell, flag ? 1L : 0L);
        } else if (kind == Kind.FLOAT && value instanceof Double number) {
            cells.writeInt(cell, Double.doubleToRawLongBits(number));
        } else if (kind == Kind.TEXT && value instanceof String text) {
            cells.store(new int[] {cell}, new Object[] {text});
        } else if (kind == Kind.VALUE && value != uninitialized) {
            byte[] bytes = codec.encode(value);
            if (bytes == null) cells.writeInt(cell, HELD_AS_OBJECT);
            else cells.store(new int[] {cell}, new Object[] {bytes});
            setObject(index, bytes == null ? value : uninitialized);
        } else {
            throw new IllegalStateException("actor state field " + key + " is " + kind
                    + " and cannot hold " + (value == null ? "null" : value.getClass().getName()));
        }
        cells.writeInt(slot / Long.SIZE, cells.readInt(slot / Long.SIZE) | (1L << slot));
        return null;
    }

    @Override public Set<Entry<String, Object>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return names.length; }
            @Override public Iterator<Entry<String, Object>> iterator() {
                return new Iterator<>() {
                    private int next;
                    @Override public boolean hasNext() { return next < names.length; }
                    @Override public Entry<String, Object> next() {
                        if (next >= names.length) throw new NoSuchElementException();
                        int index = next++;
                        return new SimpleImmutableEntry<>(names[index], load(index));
                    }
                };
            }
        };
    }

    /** Frees the heap fields and refunds their charge. Idempotent; owning turn only. */
    @Override public void close() {
        cells.close();
        java.util.Arrays.fill(objects, null);
    }
}
