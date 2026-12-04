package dev.oreslang.parser;

import java.util.IdentityHashMap;
import java.util.Map;

/** Parser-issued, immutable association of direct source-site objects with one source snapshot.
 *  Object identity, not record equality, identifies an enrolled site.
 */
public final class SourceSnapshotOffsets<S> {
    static final int MAX_SOURCE_UNITS = 1 << 22;
    static final int MAX_SITES = 1 << 16;
    private final String source;
    private final IdentityHashMap<S, Integer> offsets;

    SourceSnapshotOffsets(String source, Map<S, Integer> offsets) {
        if (source == null || source.length() > MAX_SOURCE_UNITS || offsets == null
                || offsets.size() > MAX_SITES) throw invalid();
        this.source = source;
        this.offsets = new IdentityHashMap<>();
        for (var entry : offsets.entrySet()) {
            S site = entry.getKey(); Integer offset = entry.getValue();
            if (site == null || offset == null || offset < 0 || offset > source.length()) throw invalid();
            this.offsets.put(site, offset);
        }
    }
    public String source() { return source; }
    public int offsetOf(S site) {
        Integer offset = offsets.get(site);
        if (offset == null) throw invalid();
        return offset;
    }
    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("unbound source site or snapshot budget exceeded");
    }
}
