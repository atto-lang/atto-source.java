package dev.oreslang.compiler;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Bounded compiler-side weak identity registry; never invokes guest equality. */
final class DebugIdentityRegistry<K, V> {
    private final int capacity;
    private final ReferenceQueue<K> dead = new ReferenceQueue<>();
    private final Map<Key<K>, V> values = new HashMap<>();

    DebugIdentityRegistry(int capacity) {
        if (capacity <= 0 || capacity > 4096) throw new IllegalArgumentException("invalid registry capacity");
        this.capacity = capacity;
    }

    private static final class Key<T> extends WeakReference<T> {
        private final int hash;
        Key(T object, ReferenceQueue<T> queue) {
            super(object, queue);
            hash = System.identityHashCode(object);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key<?> key)) return false;
            T live = get();
            return live != null && live == key.get();
        }
    }

    private void expunge() {
        Reference<? extends K> ref;
        while ((ref = dead.poll()) != null) values.remove(ref);
    }

    /** Values must not retain their key directly or indirectly. */
    synchronized void putNew(K key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        expunge();
        var entry = new Key<>(key, dead);
        if (values.containsKey(entry) || values.size() >= capacity)
            throw new IllegalArgumentException("DBG_IDENTITY_REGISTRY_FULL_OR_DUPLICATE");
        values.put(entry, value);
        Reference.reachabilityFence(key);
    }

    synchronized V lookup(K key) {
        Objects.requireNonNull(key);
        expunge();
        V value = values.get(new Key<>(key, null));
        Reference.reachabilityFence(key);
        return value;
    }
}
