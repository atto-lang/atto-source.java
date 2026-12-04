package dev.oreslang.compiler;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Bounded, build-local compiler-host inventory. Not a resolver or guest API. */
final class SourceIdentityRegistry {
    private record Entry(byte[] preimage, String site) {}
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final int maxEntries;
    private final long maxBytes;
    private final Function<byte[], UUID> digest;
    private long bytes;

    SourceIdentityRegistry(int maxEntries, long maxBytes) {
        this(maxEntries, maxBytes, SourceIdentityV1::uuidOf);
    }

    // Package-private test seam: force a collision without attacking SHA-256.
    SourceIdentityRegistry(int maxEntries, long maxBytes, Function<byte[], UUID> digest) {
        if (maxEntries <= 0 || maxBytes <= 0 || digest == null)
            throw new IllegalArgumentException("invalid identity inventory budget");
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.digest = digest;
    }

    /** site is a resolver-issued declaration identity, not a label or UUID. */
    synchronized UUID register(SourceIdentityV1.Domain domain, String pkg, String site, Object... fields) {
        if (domain == null) throw new IllegalArgumentException("missing identity domain");
        boolean labeled = switch (domain) {
            case TRACE_LABEL, TRACE_LABEL_EXPLICIT, TRACE_LABEL_FILE -> true;
            default -> false;
        };
        if (labeled ? site == null || site.isEmpty() || site.length() > SourceIdentityV1.MAX_PREIMAGE_BYTES : site != null)
            throw new IllegalArgumentException("invalid declaration identity");
        byte[] preimage = SourceIdentityV1.encode(domain, pkg, fields);
        UUID id = Objects.requireNonNull(digest.apply(preimage.clone()));
        Entry old = entries.get(id);
        if (old != null) {
            if (!Arrays.equals(old.preimage(), preimage))
                throw new IllegalArgumentException("source identity UUID collision");
            if (!Objects.equals(old.site(), site))
                throw new IllegalArgumentException("duplicate labeled trace declaration");
            return id;
        }
        long cost = preimage.length + (site == null ? 0L : 2L * site.length());
        if (entries.size() >= maxEntries || cost > maxBytes - bytes)
            throw new IllegalArgumentException("source identity inventory budget exhausted");
        entries.put(id, new Entry(preimage, site));
        bytes += cost;
        return id;
    }

    synchronized int size() { return entries.size(); }
    synchronized long retainedPayloadBytes() { return bytes; }
}
