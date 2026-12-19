package dev.oreslang.types;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Diagnostic only: never grants receiver authority. One authenticated package per index. */
public final class ReceiverNamespaceGate {
    private ReceiverNamespaceGate() { }

    public static void requireLocalOwner(String namespace, String nominal, String method,
            Map<String, ? extends Set<String>> owners) {
        if (namespace == null || namespace.isBlank()
                || nominal == null || nominal.isBlank()
                || method == null || method.isBlank()) {
            throw new IllegalArgumentException("invalid out-of-line receiver declaration");
        }
        Objects.requireNonNull(owners, "nominal owner index");
        Set<String> candidates = owners.get(nominal);
        if (candidates != null && !candidates.isEmpty() && !candidates.contains(namespace)) {
            throw new IllegalArgumentException(
                    "EXTERNAL_RECEIVER_NAMESPACE_MISMATCH: mtd '" + method
                    + "' in namespace '" + namespace + "' cannot attach to receiver '"
                    + nominal + "' declared in " + new TreeSet<>(candidates));
        }
    }
}
