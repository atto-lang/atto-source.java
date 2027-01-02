package dev.oreslang.types;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Collections;

/** Compiler-local deferred loan checks on already resolved declaration identities.
 * Only known parking paths are reported by this staging analysis. No result is
 * an executable nonparking proof, particularly for callbacks or virtual calls.
 * Each file has its own graph. A call into another file names its target there,
 * and {@link #violations} follows such calls once every file is checked.
 */
public final class RuntimeParkingLoanGraph {
    /** A function of another file, or a method of its class {@code symbol}, as this file names it. */
    public record Foreign(String symbol, String method, int arity) {}
    /** Finds the declaration that {@code target} names in {@code unit}, or null. */
    public interface Linker { Object find(String unit, Foreign target); }
    private final IdentityHashMap<Object, Set<Object>> callers = new IdentityHashMap<>();
    private final Set<Object> parking = Collections.newSetFromMap(new IdentityHashMap<>());
    private record Site(Object target, String diagnostic) {}
    private final List<Site> blocked = new ArrayList<>();
    private final IdentityHashMap<Object, Foreign> foreign = new IdentityHashMap<>();

    void foreign(Object declaration, Foreign name) {
        foreign.put(declaration, name);
    }

    void markParking(Object owner) {
        if (owner != null) parking.add(owner);
    }

    void edge(Object caller, Object target, String loanDiagnostic) {
        Objects.requireNonNull(target, "resolved target");
        if (caller != null) callers.computeIfAbsent(target,
                ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(caller);
        if (loanDiagnostic != null) blocked.add(new Site(target, loanDiagnostic));
    }

    String firstViolation() {
        Set<Object> closure = parkingClosure(parking, callers);
        for (Site site : blocked) if (closure.contains(site.target())) return site.diagnostic();
        return null;
    }

    /** By file, the first call under a live loan that can park in any of these files. */
    public static java.util.Map<String, String> violations(
            java.util.Map<String, RuntimeParkingLoanGraph> units, Linker linker) {
        IdentityHashMap<Object, Object> resolved = new IdentityHashMap<>();
        IdentityHashMap<Object, Set<Object>> callers = new IdentityHashMap<>();
        Set<Object> parking = Collections.newSetFromMap(new IdentityHashMap<>());
        units.forEach((unit, graph) -> {
            graph.foreign.forEach((declaration, name) -> {
                // Only the targets that are called matter, and a name that cannot be resolved stays opaque.
                if (!graph.callers.containsKey(declaration)
                        && graph.blocked.stream().noneMatch(site -> site.target() == declaration)) return;
                Object original = linker.find(unit, name);
                if (original != null) resolved.put(declaration, original);
            });
            parking.addAll(graph.parking);
        });
        for (RuntimeParkingLoanGraph graph : units.values()) {
            graph.callers.forEach((target, from) -> callers.computeIfAbsent(
                    resolved.getOrDefault(target, target),
                    ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).addAll(from));
        }
        Set<Object> closure = parkingClosure(parking, callers);
        java.util.Map<String, String> found = new java.util.LinkedHashMap<>();
        units.forEach((unit, graph) -> {
            for (Site site : graph.blocked) {
                if (!closure.contains(resolved.getOrDefault(site.target(), site.target()))) continue;
                found.put(unit, site.diagnostic());
                return;
            }
        });
        return found;
    }

    private static Set<Object> parkingClosure(Set<Object> parking, IdentityHashMap<Object, Set<Object>> callers) {
        Set<Object> closure = Collections.newSetFromMap(new IdentityHashMap<>());
        closure.addAll(parking);
        ArrayDeque<Object> pending = new ArrayDeque<>(parking);
        while (!pending.isEmpty()) {
            Object next = pending.removeFirst();
            Set<Object> parents = callers.get(next);
            if (parents == null) continue;
            for (Object parent : parents) if (closure.add(parent)) pending.addLast(parent);
        }
        return closure;
    }

    /** Declarations differ by identity between two builds of the same source, so compare what the check reports. */
    @Override public boolean equals(Object other) {
        return this == other || other instanceof RuntimeParkingLoanGraph graph
                && parking.size() == graph.parking.size() && callers.size() == graph.callers.size()
                && blocked.stream().map(Site::diagnostic).toList()
                        .equals(graph.blocked.stream().map(Site::diagnostic).toList());
    }
    @Override public int hashCode() { return blocked.size(); }
}
