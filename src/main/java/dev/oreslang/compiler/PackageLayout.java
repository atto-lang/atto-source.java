package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Package and namespace identity for source units
 * (atto-spec language/stdlib-parity-and-runtime-integration-v2.md, section 4).
 *
 * <ul>
 *   <li>A <b>package</b> is a manifest root: a folder holding exactly one of
 *       {@code .atto.toml} (app/project), {@code .atto.pkg.toml}
 *       (library/sdk) or {@code .atto.cli.toml} (CLI tool). Every unit under
 *       it belongs to that package.</li>
 *   <li>A <b>namespace</b> is a tagged scope inside exactly one package
 *       (package manifests and namespace scopes v3, amending namespace modes
 *       v2). Namespaces never span packages:
 *     <ul>
 *       <li>{@code use namespace a.b;} is the named scope {@code a.b};</li>
 *       <li>{@code use default namespace;} is the package-root named scope,
 *           whose name is the package name;</li>
 *       <li>{@code use default namespace(n);} is the named scope made of the
 *           last n package-relative folders;</li>
 *       <li>{@code use folder namespace;} joins the other folder-mode files
 *           in the exact containing folder (full package-relative path);</li>
 *       <li>{@code use file namespace;} or no header is file-local.</li>
 *     </ul></li>
 * </ul>
 *
 * <p>Namespace names use '.' separators; '/' only appears in import paths.
 * Unit ids are logical, package-relative paths: never absolute host paths.
 * Only named scopes reach {@link Ast.Program#namespace()}; file and folder
 * scopes keep a null program namespace and are identified by {@link ScopeKey}.
 */
public record PackageLayout(Map<String, String> packageRoots, Map<String,String> pinnedUnits) {
    public PackageLayout(Map<String,String> roots) { this(roots, Map.of()); }
    public static PackageLayout pinned(Map<String,String> units) { return new PackageLayout(Map.of(),units); }
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public static final PackageLayout NONE = new PackageLayout(Map.of());

    /**
     * Derives package roots from manifests: each unit belongs to the nearest
     * enclosing folder (inside {@code workspace}) holding exactly one of
     * {@code .atto.toml}, {@code .atto.pkg.toml}, {@code .atto.cli.toml} or the
     * legacy manifest. The package name comes from {@code [package].name},
     * then {@code [project].name}, then the folder name, with '-' spelled '_'
     * so the package-root namespace is a valid dotted name. Units outside
     * every package stay singleton file packages. Nested manifests start new
     * packages, so a namespace can never span two packages.
     */
    public static PackageLayout discover(Path workspace, java.util.Collection<String> unitIds)
            throws java.io.IOException {
        Path base = workspace.toAbsolutePath().normalize();
        LinkedHashMap<String, String> roots = new LinkedHashMap<>();
        for (String unitId : unitIds) {
            Path file = base.resolve(unitId).normalize();
            if (!file.startsWith(base)) throw new IllegalArgumentException("unit escapes workspace: " + unitId);
            for (Path dir = file.getParent(); dir != null && dir.startsWith(base); dir = dir.getParent()) {
                java.util.Optional<Path> manifest = dev.oreslang.config.OresProjectConfig.manifestIn(dir);
                if (manifest.isPresent()) {
                    roots.putIfAbsent(logical(base, dir), packageNameOf(manifest.get()));
                    break;
                }
            }
        }
        return new PackageLayout(roots);
    }

    private static String logical(Path base, Path dir) {
        return base.relativize(dir).toString().replace('\\', '/');
    }

    private static String packageNameOf(Path manifest) throws java.io.IOException {
        var toml = org.tomlj.Toml.parse(manifest);
        if (toml.hasErrors()) {
            throw new IllegalArgumentException("invalid " + manifest.getFileName() + ": " + toml.errors().getFirst());
        }
        String name = toml.getString("package.name");
        if (name == null) name = toml.getString("project.name");
        if (name == null) name = manifest.toAbsolutePath().getParent().getFileName().toString();
        String spelled = name.replace('-', '_');
        if (!Pattern.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*", spelled)) {
            throw new IllegalArgumentException("package name '" + name + "' in " + manifest.getFileName()
                    + " cannot name a package-root namespace");
        }
        return spelled;
    }

    public PackageLayout {
        LinkedHashMap<String, String> normalized = new LinkedHashMap<>();
        java.util.HashSet<String> packageNames = new java.util.HashSet<>();
        for (Map.Entry<String, String> entry : packageRoots.entrySet()) {
            String root = normalizeRoot(entry.getKey());
            String name = entry.getValue();
            if (name == null || !Pattern.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*", name)) {
                throw new IllegalArgumentException("invalid package name '" + name + "'");
            }
            // This legacy API supplies names, not pinned package-instance IDs.
            // Never collapse two distinct roots into the same visibility/cache domain.
            if (!packageNames.add(name)) {
                throw new IllegalArgumentException("ambiguous package instance for name '" + name + "'");
            }
            if (normalized.putIfAbsent(root, name) != null) {
                throw new IllegalArgumentException("duplicate package root '" + root + "'");
            }
        }
        packageRoots = Map.copyOf(normalized);
        if (!packageRoots.isEmpty() && !pinnedUnits.isEmpty()) throw new IllegalArgumentException("mixed inferred and pinned layout");
        var exact=new LinkedHashMap<String,String>();
        for(var e:pinnedUnits.entrySet()){
            String id=Path.of(e.getKey()).normalize().toString().replace('\\','/');
            if(id.isBlank()||!id.equals(e.getKey())||e.getValue()==null||!e.getValue().matches("p_[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid pinned package unit identity");
            exact.put(id,e.getValue());
        }
        pinnedUnits=Map.copyOf(exact);
    }

    /** How a source unit joins a namespace scope. */
    public enum ScopeKind { NAMED, FOLDER, FILE }

    /**
     * Canonical scope key within a package: (package, kind, key). Named keys
     * are dotted names, folder keys are package-relative folder paths (the
     * empty string is the package root folder) and file keys are unit ids.
     * Named and folder keys never merge, even for the same spelling.
     */
    public record ScopeKey(String packageId, ScopeKind kind, String key) {
        public ScopeKey {
            java.util.Objects.requireNonNull(packageId, "packageId");
            java.util.Objects.requireNonNull(kind, "kind");
            java.util.Objects.requireNonNull(key, "key");
        }
        /** Scope label inside its package: the bare name for named scopes. */
        public String label() {
            return switch (kind) {
                case NAMED -> key;
                case FOLDER -> "folder:" + key;
                case FILE -> "file:" + key;
            };
        }
        /** Package-qualified label, {@code packageId#label}. */
        public String qualified() { return packageId + "#" + label(); }
        /** Whether several units can share this scope. */
        public boolean shared() { return kind != ScopeKind.FILE; }
    }

    /** The package name owning a unit, or null outside every package. */
    public String packageName(String unitId) {
        String root = rootOf(unitId);
        return root == null ? null : packageRoots.get(root);
    }

    /**
     * The tagged scope of a unit given its raw parsed header (one of the
     * parser markers, a dotted name, or null when the header is omitted).
     */
    public ScopeKey scopeOf(String unitId, String declared) {
        String pkg = packageId(unitId);
        if (declared == null || Parser.FILE_NAMESPACE_MARKER.equals(declared)) {
            return new ScopeKey(pkg, ScopeKind.FILE, unitId);
        }
        if (Parser.FOLDER_NAMESPACE_MARKER.equals(declared)) {
            if (pinnedUnits.containsKey(unitId))
                throw new IllegalArgumentException("folder namespace not admitted by pinned layout");
            String root = rootOf(unitId);
            String relative = root == null || root.isEmpty() ? unitId : unitId.substring(root.length() + 1);
            int slash = relative.lastIndexOf('/');
            return new ScopeKey(pkg, ScopeKind.FOLDER, slash < 0 ? "" : relative.substring(0, slash));
        }
        String named = effectiveNamespace(unitId, declared);
        return named == null
                ? new ScopeKey(pkg, ScopeKind.FILE, unitId)
                : new ScopeKey(pkg, ScopeKind.NAMED, named);
    }

    /** The package root owning a unit (longest matching root), or null. */
    public String rootOf(String unitId) {
        String best = null;
        for (String root : packageRoots.keySet()) {
            boolean contains = root.isEmpty() || unitId.startsWith(root + "/");
            if (contains && (best == null || root.length() > best.length())) best = root;
        }
        return best;
    }

    public String packageId(String unitId) {
        if(pinnedUnits.containsKey(unitId))return "pkg:"+pinnedUnits.get(unitId);
        String root = rootOf(unitId);
        return root == null ? "file:" + unitId : "pkg:" + packageRoots.get(root);
    }

    /** Folder names between the owning package root (or the id start) and the file. */
    private List<String> folders(String unitId) {
        String root = rootOf(unitId);
        String relative = root == null || root.isEmpty() ? unitId : unitId.substring(root.length() + 1);
        List<String> parts = new ArrayList<>(List.of(relative.split("/")));
        parts.removeLast();
        return parts;
    }

    /**
     * The named namespace a unit actually has: its explicit (dotted) header,
     * a derived {@code use default namespace(n)} header, or the package name
     * for {@code use default namespace;}. File-local, folder and omitted
     * headers have no name and return null (see {@link #scopeOf}).
     */
    public String effectiveNamespace(String unitId, String declared) {
        if (Parser.FILE_NAMESPACE_MARKER.equals(declared) || Parser.FOLDER_NAMESPACE_MARKER.equals(declared)) {
            // File and folder scopes are identified by ScopeKey, not by a name.
            return null;
        }
        if(pinnedUnits.containsKey(unitId)){
            if(declared!=null&&(declared.startsWith(Parser.DERIVED_NAMESPACE_PREFIX)
                    ||Parser.ROOT_NAMESPACE_MARKER.equals(declared)))
                throw new IllegalArgumentException("derived namespace not admitted by pinned layout");
            return declared;
        }
        if (Parser.ROOT_NAMESPACE_MARKER.equals(declared)) {
            // The package-root namespace is named after the package. A source
            // outside every package is its own singleton package, so its root
            // namespace is file-local.
            return packageName(unitId);
        }
        if (declared != null && declared.startsWith(Parser.DERIVED_NAMESPACE_PREFIX)) {
            int depth = Integer.parseInt(declared.substring(Parser.DERIVED_NAMESPACE_PREFIX.length()));
            List<String> folders = folders(unitId);
            if (folders.size() < depth) {
                throw new IllegalArgumentException("use default namespace(" + depth + ") in '" + unitId
                        + "' needs " + depth + " enclosing folder(s) inside its package");
            }
            return join(folders.subList(folders.size() - depth, folders.size()), unitId);
        }
        // An omitted header is file-local (namespace modes v2): no implicit
        // folder or package enrollment.
        return declared;
    }

    /** Rewrites a derived/missing header to the effective namespace. */
    public Ast.Program withEffectiveNamespace(String unitId, Ast.Program program) {
        String effective = effectiveNamespace(unitId, program.namespace());
        if (java.util.Objects.equals(effective, program.namespace())) return program;
        return new Ast.Program(effective, program.imports(), program.modules(), program.exports());
    }

    private static String join(List<String> folders, String unitId) {
        for (String folder : folders) {
            if (!SEGMENT.matcher(folder).matches() || folder.equals(Parser.ROOT_MODULE)) {
                throw new IllegalArgumentException("folder '" + folder + "' in '" + unitId
                        + "' is not a valid namespace segment; add an explicit 'use namespace' header");
            }
        }
        return String.join(".", folders);
    }

    private static String normalizeRoot(String root) {
        if (root == null) throw new IllegalArgumentException("package root cannot be null");
        String normalized = root.isEmpty() ? "" : Path.of(root).normalize().toString().replace('\\', '/');
        if (normalized.equals(".")) normalized = "";
        if (normalized.startsWith("/") || normalized.startsWith("..")) {
            throw new IllegalArgumentException("package root must be a logical relative path: " + root);
        }
        return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }
}
