package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.ExtensionMethods;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;
import dev.oreslang.stdlib.CoreLibrarySources;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cross-file import graph/link validation.
 *
 * Import cycles are legal. Strongly connected components are initialization
 * barriers: every unit in the component must be loaded/linked before any init
 * hook in that component may execute.
 */
final class ImportGraph {
    private ImportGraph() { }

    static String resolveImportUnitId(String unitId, Ast.ImportDecl imported, Set<String> available) {
        return resolveImportUnitId(unitId, imported, available, Map.of());
    }

    static String resolveImportUnitId(
            String unitId,
            Ast.ImportDecl imported,
            Set<String> available,
            Map<String, Map<String, String>> importResolutions) {
        ImportRules.validate(imported);
        if (ImportRules.isJavaPath(imported.path())) return null;

        String normalizedUnitId = normalizeUnitId(unitId);
        String resolved = importResolutions
                .getOrDefault(normalizedUnitId, Map.of())
                .get(imported.path());

        // Reserved std/core/alloc identities must not be resolved through
        // the general relative/source/package fallback. The trusted source
        // closure collector registers an exact dependency on the built-in
        // unit; an arbitrary caller-supplied path must never substitute for
        // that namespace, even if it is present in the compilation unit set.
        String expectedBuiltin = CoreLibrarySources.requiredRegisteredBuiltinUnitId(imported.path());
        if (expectedBuiltin != null) {
            if (resolved == null) {
                throw new IllegalArgumentException(
                        "registered built-in import '" + imported.path()
                                + "' requires an authenticated source-unit resolution");
            }
            String target = normalizeUnitId(resolved);
            if (!expectedBuiltin.equals(target)) {
                throw new IllegalArgumentException(
                        "built-in import '" + imported.path()
                                + "' cannot be redirected to '" + target
                                + "' (expected '" + expectedBuiltin + "')");
            }
            rejectSelfImport(normalizedUnitId, imported.path(), target);
            if (!available.contains(target)) {
                throw new IllegalArgumentException(
                        "registered built-in source unit is missing: '" + target + "'");
            }
            return target;
        }

        if (resolved != null) {
            String normalizedResolved = normalizeUnitId(resolved);
            ImportRules.requireGuestSafePath(normalizedResolved);
            rejectSelfImport(normalizedUnitId, imported.path(), normalizedResolved);
            if (!available.contains(normalizedResolved)) {
                throw new IllegalArgumentException(
                        "resolved import '" + imported.path() + "' from '" + unitId
                                + "' points to source unit that was not supplied: '" + normalizedResolved + "'");
            }
            return normalizedResolved;
        }

        if (ImportRules.packageSelector(imported.path()) != null) {
            throw ImportRules.unlinkedPackage(imported.path());
        }

        String raw = imported.path().replace('\\', '/');
        // `+src/durable/ids` names a unit from the project root (atto-spec
        // GCG-03, language/static-imports-v2.md); unit ids are root-relative.
        boolean projectRoot = raw.startsWith("+");
        if (projectRoot) raw = raw.substring(1);
        Path parent = Path.of(unitId).getParent();
        Path candidatePath = raw.startsWith(".")
                ? (parent == null ? Path.of(raw) : parent.resolve(raw)).normalize()
                : Path.of(raw).normalize();
        String candidate = normalizeUnitId(candidatePath.toString());
        ImportRules.requireGuestSafePath(candidate);
        candidate = ImportRules.selectSourceUnit(normalizedUnitId, candidate, available::contains);
        rejectSelfImport(normalizedUnitId, imported.path(), candidate);
        if (available.contains(candidate)) return candidate;
        if (projectRoot) {
            throw new IllegalArgumentException("project import '" + imported.path() + "' from '" + unitId
                    + "' does not resolve to a supplied source unit");
        }
        if (raw.startsWith(".")) {
            throw new IllegalArgumentException("relative import '" + imported.path() + "' from '" + unitId
                    + "' does not resolve to a supplied Oreslang/mixed source unit");
        }
        return null;
    }

    static Map<String, Set<String>> resolveDependencies(
            Map<String, Ast.Program> programs,
            Set<String> available) {
        return resolveDependencies(programs, available, Map.of());
    }

    static Map<String, Set<String>> resolveDependencies(
            Map<String, Ast.Program> programs,
            Set<String> available,
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, Set<String>> dependencies = new LinkedHashMap<>();
        for (Map.Entry<String, Ast.Program> entry : programs.entrySet()) {
            LinkedHashSet<String> resolved = new LinkedHashSet<>();
            for (Ast.ImportDecl imported : entry.getValue().imports()) {
                String target = resolveImportUnitId(entry.getKey(), imported, available, importResolutions);
                if (target != null) resolved.add(target);
            }
            dependencies.put(entry.getKey(), Set.copyOf(resolved));
        }
        return Map.copyOf(dependencies);
    }

    static void validateLinkedImports(Map<String, Ast.Program> programs) {
        validateLinkedImports(programs, Map.of());
    }

    static void validateLinkedImports(
            Map<String, Ast.Program> programs,
            Map<String, Map<String, String>> importResolutions) {
        Set<String> available = programs.keySet();
        for (Map.Entry<String, Ast.Program> entry : programs.entrySet()) {
            String importer = entry.getKey();
            Reexports.validate(importer, entry.getValue());
            for (Ast.ImportDecl imported : entry.getValue().imports()) {
                String targetId = resolveImportUnitId(importer, imported, available, importResolutions);
                if (targetId == null) continue; // package resolver owns unresolved non-relative imports.
                Ast.Program target = programs.get(targetId);
                if (imported.wildcard()) continue;
                for (String name : imported.names()) {
                    int matches = exportedMatches(target, imported.kind(), name);
                    if (matches == 0 && Reexports.find(
                            targetId, imported.kind(), name, programs, importResolutions) != null) matches = 1;
                    if (matches == 0) {
                        rejectExtensionImport(target, imported, name, importer, targetId);
                        throw new IllegalArgumentException("import " + imported.kind().name().toLowerCase()
                                + " '" + name + "' from '" + imported.path() + "' in '" + importer
                                + "' does not match an exported declaration in '" + targetId + "'");
                    }
                    if (matches > 1) {
                        throw new IllegalArgumentException("import " + imported.kind().name().toLowerCase()
                                + " '" + name + "' from '" + imported.path() + "' in '" + importer
                                + "' is ambiguous in '" + targetId + "'");
                    }
                }
            }
        }
    }

    /** Names why an import of, or as, an extension finds nothing. Other imports keep their own message. */
    private static void rejectExtensionImport(
            Ast.Program target, Ast.ImportDecl imported, String name, String importer, String targetId) {
        boolean asExtension = ExtensionMethods.isExtension(name);
        String written = asExtension ? ExtensionMethods.methodName(name) : name;
        String where = "'" + written + "' from '" + imported.path() + "' in '" + importer + "'";
        boolean isExtension = false;
        boolean other = false;
        for (Ast.ModuleDecl module : target.modules()) {
            if (!module.name().equals(Parser.ROOT_MODULE)) continue;
            isExtension |= ExtensionMethods.find(module, written) != null;
            other |= module.declarations().stream().anyMatch(each -> switch (each) {
                case Ast.FunctionDecl fn -> fn.name().equals(written);
                case Ast.ClassDecl klass -> klass.name().equals(written);
                case Ast.InterfaceDecl iface -> iface.name().equals(written);
                case Ast.TypeAliasDecl alias -> alias.name().equals(written);
                default -> false;
            });
        }
        if (isExtension && !asExtension) {
            throw new IllegalArgumentException("E_IMPORT_KIND: " + where
                    + " is an extension; use 'import extension " + written + "'");
        }
        if (!asExtension) return;
        if (isExtension) {
            throw new IllegalArgumentException("E_PRIVATE: extension " + where + " is not public");
        }
        if (other) throw new IllegalArgumentException("E_IMPORT_KIND: " + where + " is not an extension");
        throw new IllegalArgumentException("E_UNBOUND: '" + targetId + "' declares no extension " + where);
    }

    static int exportedMatches(Ast.Program program, Ast.ImportKind kind, String name) {
        int matches = 0;
        for (Ast.ModuleDecl module : program.modules()) {
            if (kind == Ast.ImportKind.MODULE) {
                // Imported modules are public nominal exports, not just any
                // source-level namespace. Private/default modules cannot be
                // selected through a cross-file `import module` declaration.
                if (!module.name().equals(Parser.ROOT_MODULE)
                        && module.name().equals(name)
                        && module.visibility() == Ast.Visibility.PUBLIC) matches++;
                continue;
            }

            // A declaration marked public does not escape a private
            // containing module. For file-root exports the synthetic root
            // acts as the ordinary public source surface.
            if (!module.name().equals(Parser.ROOT_MODULE)
                    && module.visibility() != Ast.Visibility.PUBLIC) continue;
            for (Ast.Decl decl : module.declarations()) {
                boolean matched = switch (kind) {
                    case FUNCTION -> decl instanceof Ast.FunctionDecl fn
                            && fn.visibility() == Ast.Visibility.PUBLIC
                            && fn.kind() == Ast.CallableKind.FNC
                            && fn.actorKind() == Ast.ActorKind.NONE
                            && fn.genericParameters().isEmpty()
                            && fn.name().equals(name);
                    case ACTOR -> decl instanceof Ast.ClassDecl klass
                            && klass.actorKind() != Ast.ActorKind.NONE
                            && klass.visibility() == Ast.Visibility.PUBLIC
                            && klass.name().equals(name);
                    case CLASS -> decl instanceof Ast.ClassDecl klass
                            && klass.visibility() == Ast.Visibility.PUBLIC
                            && klass.actorKind() == Ast.ActorKind.NONE
                            && !dev.oreslang.types.TypeChecker.isStruct(klass)
                            && klass.name().equals(name);
                    case ENUM -> decl instanceof Ast.EnumDecl enumeration
                            && enumeration.visibility() == Ast.Visibility.PUBLIC
                            && enumeration.name().equals(name);
                    case INTERFACE -> decl instanceof Ast.InterfaceDecl iface
                            && iface.declarationKind() == Ast.InterfaceKind.INTERFACE
                            && iface.visibility() == Ast.Visibility.PUBLIC
                            && iface.name().equals(name);
                    case CONTRACT -> decl instanceof Ast.InterfaceDecl iface
                            && iface.moduleContract()
                            && iface.visibility() == Ast.Visibility.PUBLIC
                            && iface.name().equals(name);
                    case TYPE -> decl instanceof Ast.TypeAliasDecl alias
                            && alias.visibility() == Ast.Visibility.PUBLIC
                            && alias.name().equals(name);
                    case TYPES -> (decl instanceof Ast.InterfaceDecl iface
                                    // A type-selector cannot import a module
                                    // contract as an ordinary nominal value
                                    // interface or trait authority.
                                    && iface.declarationKind() != Ast.InterfaceKind.CONTRACT
                                    && !iface.moduleContract()
                                    && iface.visibility() == Ast.Visibility.PUBLIC
                                    && iface.name().equals(name))
                            || (decl instanceof Ast.TypeAliasDecl alias
                                    && alias.visibility() == Ast.Visibility.PUBLIC
                                    && alias.name().equals(name));
                    // Traits and interfaces share an AST record but never
                    // nominal declaration kind or import authority.
                    case TRAIT -> decl instanceof Ast.InterfaceDecl iface
                            && iface.declarationKind() == Ast.InterfaceKind.TRAIT
                            && iface.visibility() == Ast.Visibility.PUBLIC
                            && iface.name().equals(name);
                    case STRUCT -> decl instanceof Ast.ClassDecl klass
                            && klass.visibility() == Ast.Visibility.PUBLIC
                            && dev.oreslang.types.TypeChecker.isStruct(klass)
                            && klass.name().equals(name);
                    case ALL -> (decl instanceof Ast.FunctionDecl fn
                                    && fn.visibility() == Ast.Visibility.PUBLIC
                                    && fn.name().equals(name))
                            || (decl instanceof Ast.ClassDecl klass
                                    && klass.visibility() == Ast.Visibility.PUBLIC
                                    && klass.name().equals(name));
                    case MODULE, CONST -> false;
                };
                if (matched) matches++;
            }
        }
        return matches;
    }

    /**
     * Dependency-first SCC order. Members inside one SCC are lexicographically
     * ordered so init order is deterministic even though the cycle itself does
     * not define an order.
     */
    static List<List<String>> initializationGroups(Map<String, Set<String>> dependencies) {
        if (dependencies.isEmpty()) return List.of();

        Tarjan tarjan = new Tarjan(dependencies);
        List<List<String>> components = tarjan.components();
        Map<String, Integer> componentOf = new HashMap<>();
        for (int i = 0; i < components.size(); i++) {
            for (String unit : components.get(i)) componentOf.put(unit, i);
        }

        Map<Integer, Set<Integer>> componentDeps = new LinkedHashMap<>();
        for (int i = 0; i < components.size(); i++) componentDeps.put(i, new LinkedHashSet<>());
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            int from = componentOf.get(entry.getKey());
            for (String dependency : entry.getValue()) {
                Integer to = componentOf.get(dependency);
                if (to != null && to != from) componentDeps.get(from).add(to);
            }
        }

        List<Integer> componentIds = new ArrayList<>(componentDeps.keySet());
        componentIds.sort(Comparator.comparing(i -> components.get(i).getFirst()));

        List<List<String>> ordered = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        Set<Integer> visiting = new HashSet<>();
        for (int component : componentIds) {
            visitComponent(component, componentDeps, components, visited, visiting, ordered);
        }
        return List.copyOf(ordered);
    }

    private static void visitComponent(
            int component,
            Map<Integer, Set<Integer>> dependencies,
            List<List<String>> components,
            Set<Integer> visited,
            Set<Integer> visiting,
            List<List<String>> ordered) {
        if (visited.contains(component)) return;
        if (!visiting.add(component)) {
            throw new IllegalStateException("condensed import graph unexpectedly contains a cycle");
        }
        List<Integer> deps = new ArrayList<>(dependencies.getOrDefault(component, Set.of()));
        deps.sort(Comparator.comparing(i -> components.get(i).getFirst()));
        for (int dependency : deps) {
            visitComponent(dependency, dependencies, components, visited, visiting, ordered);
        }
        visiting.remove(component);
        visited.add(component);
        ordered.add(components.get(component));
    }

    private static void rejectSelfImport(String importerId, String importPath, String targetId) {
        if (importerId.equals(targetId)) {
            throw new IllegalArgumentException(
                    "source unit '" + importerId + "' cannot import itself via '" + importPath + "'");
        }
    }

    static String normalizeUnitId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("source unit id cannot be blank");
        return Path.of(id).normalize().toString().replace('\\', '/');
    }

    private static final class Tarjan {
        private final Map<String, Set<String>> graph;
        private final Map<String, Integer> index = new HashMap<>();
        private final Map<String, Integer> lowLink = new HashMap<>();
        private final ArrayDeque<String> stack = new ArrayDeque<>();
        private final Set<String> onStack = new HashSet<>();
        private final List<List<String>> components = new ArrayList<>();
        private int nextIndex;

        private Tarjan(Map<String, Set<String>> graph) {
            this.graph = graph;
        }

        private List<List<String>> components() {
            List<String> vertices = new ArrayList<>(graph.keySet());
            vertices.sort(String::compareTo);
            for (String vertex : vertices) {
                if (!index.containsKey(vertex)) strongConnect(vertex);
            }
            return List.copyOf(components);
        }

        private void strongConnect(String vertex) {
            int current = nextIndex++;
            index.put(vertex, current);
            lowLink.put(vertex, current);
            stack.push(vertex);
            onStack.add(vertex);

            List<String> edges = new ArrayList<>(graph.getOrDefault(vertex, Set.of()));
            edges.sort(String::compareTo);
            for (String next : edges) {
                if (!graph.containsKey(next)) continue;
                if (!index.containsKey(next)) {
                    strongConnect(next);
                    lowLink.put(vertex, Math.min(lowLink.get(vertex), lowLink.get(next)));
                } else if (onStack.contains(next)) {
                    lowLink.put(vertex, Math.min(lowLink.get(vertex), index.get(next)));
                }
            }

            if (lowLink.get(vertex).equals(index.get(vertex))) {
                List<String> component = new ArrayList<>();
                String member;
                do {
                    member = stack.pop();
                    onStack.remove(member);
                    component.add(member);
                } while (!member.equals(vertex));
                component.sort(String::compareTo);
                components.add(List.copyOf(component));
            }
        }
    }
}
