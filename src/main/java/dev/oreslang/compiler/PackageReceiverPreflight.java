package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorReceiverBinder;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Package-layout-scoped receiver diagnostics before per-unit checking.
 * The supplied layout is the compiler caller's ownership boundary; this
 * class neither authenticates a manifest nor grants execution authority.
 * Raw programs must already have effective namespaces resolved by the layout.
 */
final class PackageReceiverPreflight {
    private PackageReceiverPreflight() { }

    static void validate(PackageLayout layout, Map<String, Ast.Program> units) {
        Map<String, Map<String, Ast.Program>> groups = new TreeMap<>();
        Set<String> active = new TreeSet<>();
        for (var unit : units.entrySet()) {
            String id = unit.getKey();
            String pkg = layout.packageId(id);
            if (!pkg.startsWith("pkg:")) continue; // no cross-file owner claim
            Ast.Program program = unit.getValue();
            boolean external = program.modules().stream()
                    .filter(m -> Parser.ROOT_MODULE.equals(m.name()))
                    .flatMap(m -> m.declarations().stream())
                    .anyMatch(d -> d instanceof Ast.ExternalActorMethodDecl);
            String namespace = program.namespace();
            if (namespace == null || namespace.isBlank()) {
                if (external) {
                    throw new SourceUnitDiagnosticException(id, Parser.ROOT_MODULE, "",
                            new IllegalArgumentException("UNRESOLVED_RECEIVER_NAMESPACE: package receiver requires effective namespace"));
                }
                continue; // unnamed units cannot supply namespace-owned types
            }
            // Pinned file plans use absolute physical IDs; the binder accepts
            // logical relative IDs only. Keep the two ID domains disjoint,
            // preserve complete paths (including case), and never grant
            // membership by stripping a basename or guessing a common root.
            String binderId = id.startsWith("/")
                    ? "physical/" + id.substring(1) : "logical/" + id;
            if (groups.computeIfAbsent(pkg, ignored -> new TreeMap<>())
                    .putIfAbsent(binderId, program) != null) {
                throw new IllegalArgumentException("ambiguous package receiver source ID: " + id);
            }
            if (external) active.add(pkg);
        }
        for (String pkg : active) {
            // Recomputed on every build: no stale or cross-package owner index.
            ActorReceiverBinder.bindSourceSet(pkg, groups.get(pkg));
        }
    }
}
