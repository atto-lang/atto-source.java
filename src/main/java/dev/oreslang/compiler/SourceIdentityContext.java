package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Compiler-host value for already resolved invocation metadata, not a resolver or guest API. */
record SourceIdentityContext(String packageId, String path, String routineKey,
                             long line, long column, List<Long> expansionPath) {
    SourceIdentityContext {
        if (expansionPath == null || expansionPath.size() > SourceIdentityV1.MAX_PREIMAGE_BYTES / 4)
            throw new IllegalArgumentException("invalid expansion path");
        for (Long index : expansionPath)
            if (index == null || index < 0 || index > 0xffffffffL)
                throw new IllegalArgumentException("invalid expansion index");
        expansionPath = List.copyOf(expansionPath);
        // Validate the entire context against the existing schema and preimage budget.
        SourceIdentityV1.generate(TRACE_SITE, packageId, path, routineKey, line, column,
                indices(expansionPath));
    }

    static SourceIdentityContext direct(String pkg, String path, String routine, long line, long column) {
        return new SourceIdentityContext(pkg, path, routine, line, column, List.of());
    }

    /** Forwarding keeps the original user invocation. Generated siblings append distinct indices. */
    SourceIdentityContext forward() { return this; }

    SourceIdentityContext child(long index) {
        if (index < 0 || index > 0xffffffffL || expansionPath.size() >= SourceIdentityV1.MAX_PREIMAGE_BYTES / 4)
            throw new IllegalArgumentException("invalid expansion index or depth");
        var next = new ArrayList<>(expansionPath);
        next.add(index);
        return new SourceIdentityContext(packageId, path, routineKey, line, column, next);
    }

    String fileName() { return path.substring(path.lastIndexOf('/') + 1); }
    UUID fileId() { return SourceIdentityV1.generate(FILE, packageId, path); }
    UUID routineId() { return SourceIdentityV1.generate(ROUTINE, packageId, routineKey); }
    UUID traceId() {
        return SourceIdentityV1.generate(TRACE_SITE, packageId, path, routineKey, line, column, indices(expansionPath));
    }
    UUID labeledTraceId(String label) {
        return SourceIdentityV1.generate(TRACE_LABEL, packageId, routineKey, label);
    }
    UUID explicitTraceId(String stableRoutineKey, String label) {
        return SourceIdentityV1.generate(TRACE_LABEL_EXPLICIT, packageId, stableRoutineKey, label);
    }

    private static long[] indices(List<Long> path) {
        return path.stream().mapToLong(Long::longValue).toArray();
    }
}
