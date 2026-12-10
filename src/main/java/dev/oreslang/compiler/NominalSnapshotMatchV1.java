package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;

/** Snapshot-local structural matching. Neither the supplied scope digest nor
 * completeness is authenticated here. No compiler or discharge proof authority. */
public final class NominalSnapshotMatchV1 {
    private NominalSnapshotMatchV1() {}
    public record Key(String snapshot, int ordinal) {}
    public static final class Snapshot {
        private final String digest;
        private final int count;
        private final Hierarchy hierarchy;
        private Snapshot(String digest, int count, Hierarchy hierarchy) {
            this.digest = digest; this.count = count; this.hierarchy = hierarchy;
        }
        public String digest() { return digest; }
        public Key key(int ordinal) {
            if (ordinal < 0 || ordinal >= count) throw new IllegalArgumentException("unknown declaration");
            return new Key(digest, ordinal);
        }
        /** Structural key membership without allocating another key or exception. */
        boolean local(Key key) {
            return key != null && digest.equals(key.snapshot()) && key.ordinal() >= 0 && key.ordinal() < count;
        }
        /** A stale or foreign key is unknown even when its ordinal coincides. */
        public Evidence match(String expectedSnapshot, Key payload, Payload mode, Key handler) {
            if (!digest.equals(expectedSnapshot) || !local(payload) || !local(handler) || mode == null)
                return Evidence.UNKNOWN;
            return hierarchy.match(payload.ordinal(), mode, handler.ordinal());
        }
    }
    /** Scope must identify the declaration inventory and dependencies independently.
     * Parent order is immaterial; duplicate parents are rejected by validation. */
    public static Snapshot validate(String scope, List<Type> input, boolean complete) {
        if (scope == null || !scope.matches("[0-9a-f]{64}") || input == null
                || input.isEmpty() || input.size() > 128)
            throw new IllegalArgumentException("invalid nominal scope or inventory");
        var types = List.copyOf(input);
        var hierarchy = Hierarchy.validate(types, complete);
        var canonical = new StringBuilder("atto-nominal-snapshot-v1\n").append(scope).append('\n')
                .append(complete ? "COMPLETE_ASSUMED\n" : "PARTIAL\n");
        for (Type t : types) {
            canonical.append("T\t").append(t.id());
            for (int p : t.parents().stream().sorted().toList()) canonical.append('\t').append(p);
            canonical.append('\n');
        }
        canonical.append("Z\t").append(types.size()).append('\n');
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.US_ASCII)));
            return new Snapshot(digest, types.size(), hierarchy);
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
