package dev.oreslang.runtime;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.interop.MixedSourceUnit;
import dev.oreslang.stdlib.CoreLibrarySources;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Narrow host-only evidence for checked-i64 application imports with resolved
 * extensionless/manifest spelling. Existing compiler-library admission and
 * standalone parsing are unchanged. The constructor is not exposed; the
 * trusted linked runner checks the same snapshot it will register and execute.
 */
public final class CheckedLinkedImportAdmission {
    private final IncrementalCompiler.CompiledUnit unit;

    private CheckedLinkedImportAdmission(IncrementalCompiler.CompiledUnit unit) {
        this.unit = unit;
    }

    public IncrementalCompiler.CompiledUnit unit() { return unit; }

    static CheckedLinkedImportAdmission forUnit(
            IncrementalCompiler.CompiledUnit root,
            IncrementalCompiler.BuildResult build,
            Map<String, MixedSourceUnit> sources,
            Map<String, Map<String, String>> resolutions) {
        if (!AttoCheckedI64Profile.select(root.sourceText(), root.unitId())
                || root.program().imports().stream().noneMatch(imported ->
                    !CoreLibrarySources.isCompilerOwnedAttoImport(imported.path())
                    && !imported.path().startsWith("java:")
                    && !imported.path().endsWith(".atto"))) return null;

        // Admit only a complete transitive graph of native, checked .atto units.
        // The iterative worklist also handles cycles without recursive stack use.
        Set<String> visited = new HashSet<>();
        var pending = new ArrayDeque<String>();
        pending.add(root.unitId());
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (!visited.add(id)) continue;
            var compiled = build.units().get(id);
            var source = sources.get(id);
            if (compiled == null || source == null || !id.equals(compiled.unitId())
                    || !id.endsWith(".atto") || source.hasJavaSource()
                    || !source.foreignIslands().isEmpty() || !source.hasOresSource()
                    || !compiled.sourceText().equals(source.oresSource())
                    || !AttoCheckedI64Profile.select(compiled.sourceText(), id)) {
                throw denied(id);
            }
            var edges = resolutions.getOrDefault(id, Map.of());
            var resolved = new HashSet<String>();
            for (var imported : compiled.program().imports()) {
                // Host classes are not Atto units; interop policy governs them.
                if (imported.path().startsWith("java:")) continue;
                String target = edges.get(imported.path());
                if (target == null || !compiled.dependencies().contains(target)) throw denied(id);
                resolved.add(target);
            }
            // Bind both individual import declarations and the complete compiler
            // dependency set. Do not trust raw spelling or an AST lease alone.
            if (!resolved.equals(compiled.dependencies())) throw denied(id);
            pending.addAll(resolved);
        }
        return new CheckedLinkedImportAdmission(root);
    }

    private static IllegalArgumentException denied(String id) {
        return new IllegalArgumentException(
                "ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED: unverified checked application unit " + id);
    }
}
