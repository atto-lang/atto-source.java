package dev.oreslang.compiler;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable host code-image binding: metadata lookup uses AST identity only. */
final class DebugProgramBinding<K,V> {
    private final String path;
    private final String digest;
    private final Map<K,V> sites;

    DebugProgramBinding(String path, String digest, IdentityHashMap<K,V> sites) {
        this.path = Objects.requireNonNull(path);
        this.digest = Objects.requireNonNull(digest);
        if (sites.isEmpty() || sites.size() > 32) throw invalid();
        for (var entry : sites.entrySet()) {
            Objects.requireNonNull(entry.getKey());
            Objects.requireNonNull(entry.getValue());
        }
        this.sites = Collections.unmodifiableMap(new IdentityHashMap<>(sites));
    }

    void verifySource(String path, String source) {
        if (!this.path.equals(path)) throw invalid();
        // Revalidate UTF-16 and length before digest comparison. A replacement
        // character produced by UTF-8 encoding must not alias approved bytes.
        new DebugSourceGrant(source, path, digest);
    }

    V requireSite(K key) {
        V value = sites.get(key);
        if (value == null) throw invalid();
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("DBG_PROGRAM_BINDING_INVALID");
    }
}
