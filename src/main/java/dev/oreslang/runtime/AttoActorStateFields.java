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
 * The {@code int}/{@code bool} fields of one source actor, held in its own
 * 32-bit native heap (atto-spec chapter 27 section 1) instead of a Java map.
 *
 * <p>Layout: word 0 is a bitmap of initialized fields, then one little-endian
 * 8-byte word per field in declaration order, as on the LLVM and .NET backends.
 * The words are one exact-size {@link ActorNativeArena.Region}, so they are
 * charged to the actor's heap budget, readable only during its own turn, freed
 * by {@link #close()} after an upgrade, and otherwise freed with the actor.</p>
 *
 * <p>The key set is fixed. Values are {@code Long} for int, {@code Boolean} for
 * bool, or the caller's "uninitialized" sentinel; anything else is refused.</p>
 */
public final class AttoActorStateFields extends AbstractMap<String, Object> implements AutoCloseable {
    /** The initialized bitmap is one word. */
    static final int MAX_FIELDS = Long.SIZE;

    public enum Kind { INT, BOOL }

    private final String[] names;
    private final Kind[] kinds;
    private final Object uninitialized;
    private final ActorNativeArena.Region words;

    private AttoActorStateFields(
            String[] names, Kind[] kinds, Object uninitialized, ActorNativeArena.Region words) {
        this.names = names;
        this.kinds = kinds;
        this.uninitialized = uninitialized;
        this.words = words;
        for (int offset = 0; offset < words.capacity(); offset += Long.BYTES) {
            words.writeLong(offset, 0L);
        }
    }

    /**
     * Storage for a new actor state, every field uninitialized. A null
     * {@code kinds} means the actor has a field this layout cannot hold; it
     * then keeps a Java map, as does a host without the native library or
     * without an actor heap. A heap budget refusal is not a fallback: it throws.
     */
    public static Map<String, Object> create(
            ActorRuntime.ActorContext<?> context, List<String> names, List<Kind> kinds, Object uninitialized) {
        Objects.requireNonNull(uninitialized, "uninitialized");
        if (kinds != null && !names.isEmpty() && names.size() <= MAX_FIELDS) {
            if (names.size() != kinds.size()) throw new IllegalArgumentException("field names and kinds differ");
            try {
                return new AttoActorStateFields(names.toArray(String[]::new), kinds.toArray(Kind[]::new),
                        uninitialized, context.heap().region((names.size() + 1) * Long.BYTES));
            } catch (UnsupportedOperationException | UnsatisfiedLinkError unavailable) {
                // No actor heap in this host; the managed map below is equivalent.
            }
        }
        LinkedHashMap<String, Object> managed = new LinkedHashMap<>();
        for (String name : names) managed.put(name, uninitialized);
        return managed;
    }

    private int indexOf(Object key) {
        for (int i = 0; i < names.length; i++) if (names[i].equals(key)) return i;
        return -1;
    }

    private Object load(int index) {
        if ((words.readLong(0) & (1L << index)) == 0) return uninitialized;
        long word = words.readLong((index + 1) * Long.BYTES);
        return kinds[index] == Kind.INT ? (Object) word : (Object) (word != 0);
    }

    @Override public int size() { return names.length; }
    @Override public boolean containsKey(Object key) { return indexOf(key) >= 0; }

    @Override public Object get(Object key) {
        int index = indexOf(key);
        return index < 0 ? null : load(index);
    }

    @Override public Object put(String key, Object value) {
        int index = indexOf(key);
        if (index < 0) throw new IllegalArgumentException("unknown actor state field " + key);
        long word;
        if (kinds[index] == Kind.INT && (value instanceof Long || value instanceof Integer)) {
            word = ((Number) value).longValue();
        } else if (kinds[index] == Kind.BOOL && value instanceof Boolean flag) {
            word = flag ? 1L : 0L;
        } else {
            throw new IllegalStateException("actor state field " + key + " is " + kinds[index]
                    + " and cannot hold " + (value == null ? "null" : value.getClass().getName()));
        }
        Object previous = load(index);
        words.writeLong((index + 1) * Long.BYTES, word);
        words.writeLong(0, words.readLong(0) | (1L << index));
        return previous;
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

    /** Frees the words and refunds their charge. Idempotent; owning turn only. */
    @Override public void close() {
        if (!words.closed()) words.close();
    }
}
