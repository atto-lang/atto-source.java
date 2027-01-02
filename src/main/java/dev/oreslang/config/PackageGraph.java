package dev.oreslang.config;

import org.tomlj.Toml;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The packages one build may import (atto-spec language/package-dependencies-v1.md).
 *
 * <p>The whole graph is read and checked before any dependency source is
 * parsed. Only declared folders are opened: there is no search path, home
 * folder, registry or network lookup.
 */
public final class PackageGraph {
    private static final int MAX_PACKAGES = PackageLock.MAX_PACKAGES;
    private static final int MAX_SOURCES = 4096;
    private static final String COMPONENT = "[a-z0-9][a-z0-9_-]{0,63}";
    private static final Pattern NAME =
            Pattern.compile("@" + COMPONENT + "\\." + COMPONENT + "\\." + COMPONENT + "|" + COMPONENT);
    private static final Pattern VERSION =
            Pattern.compile("(?:0|[1-9][0-9]{0,8})(?:\\.(?:0|[1-9][0-9]{0,8})){2}");
    private static final Pattern FOLDER = Pattern.compile("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*");
    private static final Pattern NAMESPACE =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*");
    private static final Pattern HEADER = Pattern.compile(
            "\\s*(?:use\\s+default\\s+namespace\\s*(?:\\(\\s*(\\d+)\\s*\\)\\s*)?"
                    + "|(?:use\\s+)?namespace\\s+([A-Za-z_][A-Za-z0-9_.\\s]*))");
    private static final int MAX_HEADER = 1024;
    private static final String DEFAULT = "default";

    private record Dependency(String path, String version) { }

    private record Manifest(Path file, String name, String version, Map<String, Dependency> dependencies,
                            Map<String, String> overrides, Map<String, String> namespaces,
                            Map<String, String> exports) {
        Path folder() { return file.getParent(); }
    }

    /** One package of the graph. File digests are present only for locked packages. */
    public static final class Node {
        private final Manifest manifest;
        private final Map<String, String> digests;
        private final Map<String, Node> dependencies = new HashMap<>();
        private OresProjectConfig config;

        private Node(Manifest manifest, Map<String, String> digests) {
            this.manifest = manifest;
            this.digests = digests;
        }

        public String name() { return manifest.name(); }
        public OresProjectConfig config() { return config; }

        /** The bytes compiled must be the bytes whose digest was checked. */
        public void requireVerified(Path file, String text) {
            if (!file.startsWith(manifest.folder())) {
                throw new IllegalArgumentException("E_PACKAGE_MISSING: import leaves package '" + name() + "'");
            }
            config.requireOwned(file);
            if (digests == null) return;
            String path = manifest.folder().relativize(file).toString().replace('\\', '/');
            if (!PackageLock.sha256(text.getBytes(StandardCharsets.UTF_8)).equals(digests.get(path))) {
                throw PackageLock.digest("'" + path + "' of " + name() + " changed while it was compiled");
            }
        }
    }

    private final Node root;
    private final Map<String, Node> nodes = new LinkedHashMap<>();
    /** The packages being linked, from the root down to the current one. */
    private final Set<String> open = new LinkedHashSet<>();
    private final List<List<String>> cycles = new ArrayList<>();
    private final Set<String> usedLocks = new HashSet<>();
    private final List<String> order = new ArrayList<>();
    private final PackageLock lock;
    private final Map<String, String> overrides = new TreeMap<>();
    private final Map<String, Manifest> members = new TreeMap<>();

    static boolean validName(String name) { return NAME.matcher(name).matches(); }
    static boolean validVersion(String version) { return VERSION.matcher(version).matches(); }

    /** The graph of the package that owns the entry file, or null when it has no package manifest. */
    public static PackageGraph load(OresProjectConfig root) throws IOException {
        Path manifest = root.manifestPath().orElse(null);
        if (manifest == null || !OresProjectConfig.isPackageManifest(manifest)) return null;
        return new PackageGraph(root, manifest);
    }

    private PackageGraph(OresProjectConfig config, Path file) throws IOException {
        Path folder = file.getParent();
        Manifest manifest = readManifest(folder, file.getFileName().toString(), null);
        Path lockFile = folder.resolve(PackageLock.FILE_NAME);
        lock = Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS) ? PackageLock.read(lockFile) : null;
        var roots = new ArrayList<Manifest>();
        roots.add(manifest);
        if (config.sharedFolder() != null) {
            for (String peer : config.sharedFolder().files()) {
                if (!peer.equals(file.getFileName().toString())) {
                    roots.add(readManifest(folder, peer, null));
                }
            }
        }
        for (Manifest member : roots) {
            if (member.name() != null) members.put(member.name(), member);
            if (roots.size() > 1 && (member.version() == null || member.name() == null)) {
                throw manifest(member.file(), "a shared package needs a name and version");
            }
            for (var override : member.overrides().entrySet()) {
                String prior = overrides.putIfAbsent(override.getKey(), override.getValue());
                if (prior != null && !prior.equals(override.getValue())) {
                    throw manifest(member.file(), "conflicting overrides for " + override.getKey());
                }
            }
        }
        String identities = String.join(",", roots.stream().map(m -> m.name() + "@" + m.version()).sorted().toList());
        if (lock != null && !lock.root().equals(identities)) {
            throw PackageLock.bad("belongs to " + lock.root() + ", not to this package; regenerate it");
        }
        root = new Node(manifest, null);
        root.config = config;
        if (manifest.name() != null) nodes.put(manifest.name(), root);
        link(root, null);
        // A peer may use a vendored package that the selected program cannot import.
        // Check those locks too, without exposing the peer's edges to the program.
        for (Manifest peer : roots) {
            if (peer == manifest || nodes.containsKey(peer.name())) continue;
            if (nodes.size() >= MAX_PACKAGES) throw manifest(peer.file(), "too many packages");
            Node node = new Node(peer, null);
            node.config = OresProjectConfig.load(peer.file(), Map.of());
            nodes.put(peer.name(), node);
            link(node, null);
        }
        for (String name : overrides.keySet()) {
            if (members.containsKey(name) || !nodes.containsKey(name)) {
                throw manifest(file, "[overrides] names '" + name + "', which no package uses");
            }
        }
        if (lock != null) {
            for (String name : lock.packages().keySet()) {
                if (!usedLocks.contains(name)) {
                    throw PackageLock.bad("lists '" + name + "', which no package uses; regenerate it");
                }
            }
        }
    }

    public Node root() { return root; }

    private void link(Node node, PackageLock.Entry entry) throws IOException {
        Manifest manifest = node.manifest;
        open.add(manifest.name());
        if (entry != null) {
            List<String> wanted = new ArrayList<>();
            manifest.dependencies().forEach((name, dependency) -> {
                if (dependency.path() != null) {
                    throw PackageLock.bad("cannot lock '" + manifest.name() + "': it has path dependency '" + name + "'");
                }
                wanted.add(name + "@" + dependency.version());
            });
            // The lock sorts whole "name@version" strings, which is not name order:
            // "a.http2@1.0.0" comes before "a.http@1.0.0".
            wanted.sort(null);
            if (!wanted.equals(entry.deps())) {
                throw PackageLock.bad("does not match the dependencies of '" + manifest.name() + "'; regenerate it");
            }
        }
        for (Map.Entry<String, Dependency> declared : manifest.dependencies().entrySet()) {
            node.dependencies.put(declared.getKey(), resolve(manifest, declared.getKey(), declared.getValue()));
        }
        open.remove(manifest.name());
        if (manifest.name() != null) order.add(manifest.name());
    }

    /** Package names, dependencies first. In a cycle, the package reached first comes last. */
    List<String> order() { return List.copyOf(order); }

    /** Ways from a package back to itself. Every cycle of the graph shares a dependency with one of them. */
    List<List<String>> cycles() { return List.copyOf(cycles); }

    /** One line for each of {@link #cycles()}: they compile, but the registry refuses such packages. */
    public List<String> warnings() {
        return cycles.stream().map(way -> "warning: W_PACKAGE_CYCLE: " + String.join(" -> ", way)
                + "; packages that depend on each other cannot be published").toList();
    }

    private List<String> wayBackTo(String name) {
        List<String> way = new ArrayList<>(open);
        way = new ArrayList<>(way.subList(way.indexOf(name), way.size()));
        way.add(name);
        return List.copyOf(way);
    }

    private Node resolve(Manifest from, String name, Dependency declared) throws IOException {
        // The root decides for every package, so that the graph can have one version of each.
        Dependency wanted = new Dependency(declared.path(),
                overrides.getOrDefault(name, declared.version()));
        Manifest peer = members.get(name);
        if (members.size() > 1 && peer != null && !name.equals(from.name())) {
            if (!peer.file().getFileName().toString().equals(OresProjectConfig.ATTO_MANIFEST_NAME)) {
                throw manifest(from.file(), "only a library may be imported: " + name);
            }
            if (wanted.path() == null || (from.folder().equals(peer.folder()) && !".".equals(wanted.path()))) {
                throw manifest(from.file(), "the sibling library requires path = \".\"");
            }
        }
        PackageLock.Entry entry = null;
        Path base = from.folder();
        String spelled = wanted.path();
        if (spelled == null) {
            if (lock == null) {
                throw PackageLock.bad("is missing; '" + from.name() + "' needs " + name + "@" + wanted.version());
            }
            entry = lock.packages().get(name);
            if (entry == null || !accepts(wanted.version(), entry.version())) {
                throw PackageLock.bad("does not have " + name + "@" + wanted.version()
                        + ", which '" + from.name() + "' needs; regenerate it");
            }
            usedLocks.add(name);
            if (entry.vendor() == null && entry.dependencyPath() == null) {
                throw PackageLock.bad("says " + entry.id() + " is not vendored; compiling never downloads packages");
            }
            base = root.manifest.folder();
            spelled = entry.vendor();
        }
        Path folder = entry != null && entry.dependencyPath() != null
                ? PackageLock.dependencyFolder(root.config.dependencyRoot(), entry)
                : folder(base, spelled, name, from.name());
        if (peer != null && !peer.folder().equals(folder)) {
            throw new IllegalArgumentException("E_PACKAGE_CONFLICT: " + name + " conflicts with " + peer.file());
        }
        Node known = nodes.get(name);
        if (known != null) {
            // A link cannot alias a previously accepted path dependency and bypass its digest.
            if ((entry != null) != (known.digests != null) || !known.manifest.folder().equals(folder)) {
                throw new IllegalArgumentException("E_PACKAGE_CONFLICT: '" + name + "' is both "
                        + known.manifest.folder() + " and " + folder);
            }
            requireVersion(known.manifest, wanted.version(), from.name());
            if (name.equals(from.name())) {
                throw new IllegalArgumentException("E_PACKAGE_CYCLE: '" + name + "' depends on itself");
            }
            // The root was read as what is built; here it is a dependency, which only a library can be.
            if (known == root) readManifest(folder, OresProjectConfig.ATTO_MANIFEST_NAME, name);
            if (open.contains(name)) cycles.add(wayBackTo(name));
            return known;
        }
        if (nodes.size() >= MAX_PACKAGES) {
            throw new IllegalArgumentException("E_PACKAGE_MANIFEST: more than " + MAX_PACKAGES + " packages");
        }
        TreeMap<String, String> digests = null;
        if (entry != null) {
            digests = PackageLock.fileDigests(folder);
            if (!PackageLock.treeDigest(digests).equals(entry.treeSha256())) {
                throw PackageLock.digest("files of " + entry.id() + " differ from " + PackageLock.FILE_NAME);
            }
        }
        Manifest manifest = readManifest(folder, OresProjectConfig.ATTO_MANIFEST_NAME, name);
        if (!name.equals(manifest.name())) {
            throw new IllegalArgumentException("E_PACKAGE_IDENTITY: '" + from.name() + "' asks for '" + name
                    + "', but the folder holds '" + manifest.name() + "'");
        }
        requireVersion(manifest, wanted.version(), from.name());
        Node node = new Node(manifest, digests);
        // No environment: search paths and ${NAME} must not change a dependency.
        node.config = OresProjectConfig.load(folder.resolve(OresProjectConfig.ATTO_MANIFEST_NAME), Map.of());
        nodes.put(name, node);
        link(node, entry);
        return node;
    }

    private static boolean accepts(String wanted, String version) {
        VersionRange range = VersionRange.parse(wanted);
        return range == null ? wanted.equals(version) : version != null && range.contains(version);
    }

    private static void requireVersion(Manifest manifest, String version, String from) {
        if (version != null && !accepts(version, manifest.version())) {
            throw new IllegalArgumentException("E_PACKAGE_IDENTITY: '" + from + "' asks for " + manifest.name()
                    + "@" + version + ", but the folder holds version " + manifest.version());
        }
    }

    private static Path folder(Path base, String spelled, String name, String from) throws IOException {
        Path cursor = base;
        // Fold ".." as text, then require each name exactly as it is on disk.
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        for (String part : spelled.split("/")) {
            if (part.equals(".")) continue;
            if (!part.equals("..")) parts.addLast(part);
            else if (!parts.isEmpty()) parts.removeLast();
            else if ((cursor = cursor.getParent()) == null) break;
        }
        for (String part : parts) {
            Path next = cursor == null ? null : cursor.resolve(part);
            if (next == null || !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) || !listed(cursor, part)) {
                throw missing(name, from, spelled);
            }
            cursor = next;
        }
        if (cursor == null || !Files.isRegularFile(
                cursor.resolve(OresProjectConfig.ATTO_MANIFEST_NAME), LinkOption.NOFOLLOW_LINKS)) {
            throw missing(name, from, spelled);
        }
        return cursor;
    }

    private static IllegalArgumentException missing(String name, String from, String spelled) {
        return new IllegalArgumentException("E_PACKAGE_MISSING: '" + from + "' looks for '" + name + "' in '" + spelled
                + "', but no real folder has that exact name and a " + OresProjectConfig.ATTO_MANIFEST_NAME);
    }

    private static boolean listed(Path folder, String name) throws IOException {
        try (var entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) if (entry.getFileName().toString().equals(name)) return true;
        }
        return false;
    }

    private static Manifest readManifest(Path folder, String fileName, String expected) throws IOException {
        Path file = folder.resolve(fileName);
        if (Files.size(file) > 256 * 1024) throw manifest(file, "is too large");
        TomlParseResult toml = Toml.parse(file);
        if (toml.hasErrors()) throw manifest(file, toml.errors().getFirst().toString());
        String name = string(file, toml, List.of("package", "name"));
        String version = string(file, toml, List.of("package", "version"));
        if (name != null && !validName(name)) throw manifest(file, "invalid package name '" + name + "'");
        if (version != null && !validVersion(version)) throw manifest(file, "invalid version '" + version + "'");
        String kind = string(file, toml, List.of("package", "kind"));
        String expectedKind = OresProjectConfig.APP_MANIFEST_NAMES.contains(fileName) ? "app"
                : fileName.equals(".atto.cli.toml") ? "cli"
                : fileName.equals(".atto.daemon.toml") ? "daemon" : null;
        if (expectedKind != null && kind != null && !kind.equals(expectedKind)) {
            throw manifest(file, "[package].kind is '" + kind + "', but this file describes a package of kind '"
                    + expectedKind + "'");
        }
        if (expected != null && kind != null && !kind.equals("library")) {
            throw new IllegalArgumentException("E_PACKAGE_MISSING: '" + name + "' is a package of kind '" + kind
                    + "'; only libraries can be dependencies");
        }

        TreeMap<String, Dependency> dependencies = new TreeMap<>();
        TomlTable table = table(file, toml, "dependencies");
        for (String key : table.keySet()) {
            if (!validName(key) || (name != null && name.startsWith("@") && !key.startsWith("@"))) {
                throw manifest(file, "invalid dependency name '" + key + "'");
            }
            dependencies.put(key, dependency(file, key, table.get(List.of(key))));
        }
        if (!dependencies.isEmpty() && name == null) throw manifest(file, "[dependencies] needs [package].name");

        TreeMap<String, String> overrides = new TreeMap<>();
        table = table(file, toml, "overrides");
        if (!table.isEmpty() && fileName.equals(OresProjectConfig.ATTO_MANIFEST_NAME)) {
            throw manifest(file, "[overrides] is only for the app, CLI or daemon that is built");
        }
        for (String key : table.keySet()) {
            if (!validName(key) || !(table.get(List.of(key)) instanceof String exact) || !validVersion(exact)) {
                throw manifest(file, "override '" + key + "' needs an exact MAJOR.MINOR.PATCH version");
            }
            overrides.put(key, exact);
        }

        LinkedHashMap<String, String> namespaces = new LinkedHashMap<>();
        table = table(file, toml, "namespaces");
        for (String key : table.keySet()) {
            if (!NAMESPACE.matcher(key).matches() || !(table.get(List.of(key)) instanceof String path)) {
                throw manifest(file, "invalid namespace entry '" + key + "'");
            }
            String entry = path.endsWith("/") ? path + "namespace.atto" : path;
            if (!FOLDER.matcher(entry).matches() || !entry.endsWith(".atto")
                    || List.of(entry.split("/")).stream().anyMatch(part -> part.equals(".") || part.equals(".."))) {
                throw manifest(file, "namespace '" + key + "' needs a package-relative .atto file");
            }
            if (namespaces.containsValue(entry)) throw manifest(file, "two namespaces name '" + entry + "'");
            namespaces.put(key, entry);
        }
        LinkedHashMap<String, String> exports = new LinkedHashMap<>();
        table = table(file, toml, "exports");
        for (String key : table.keySet()) {
            if (!FOLDER.matcher(key).matches() || !(table.get(List.of(key)) instanceof String target)
                    || target.equals(DEFAULT) || !namespaces.containsKey(target)) {
                throw manifest(file, "invalid export '" + key + "'");
            }
            exports.put(key, target);
        }
        return new Manifest(file, name, version, dependencies, overrides, namespaces, exports);
    }

    private static Dependency dependency(Path file, String name, Object value) {
        String path = null;
        String version = null;
        if (value instanceof String text) {
            version = text;
        } else if (value instanceof TomlTable table && !table.isEmpty()) {
            for (String key : table.keySet()) {
                if (!(table.get(List.of(key)) instanceof String text) || !(key.equals("path") || key.equals("version"))) {
                    throw manifest(file, "dependency '" + name + "' has unsupported key '" + key + "'");
                }
                if (key.equals("path")) path = text;
                else version = text;
            }
        } else {
            throw manifest(file, "dependency '" + name + "' needs a version or a { path = \"...\" } table");
        }
        if (path != null && !FOLDER.matcher(path).matches()) {
            throw manifest(file, "dependency '" + name + "' needs a relative path with '/'");
        }
        if (version != null && !validVersion(version)) {
            if (!OresProjectConfig.APP_MANIFEST_NAMES.contains(file.getFileName().toString()) || path != null) {
                throw manifest(file, "dependency '" + name + "' needs an exact MAJOR.MINOR.PATCH version");
            }
            if (VersionRange.parse(version) == null) {
                throw manifest(file, "dependency '" + name + "' needs MAJOR.MINOR.PATCH, or a range such as ^1.4.2, "
                        + "~1.4.2 or '>=1.4.2 <3.0.0'");
            }
        }
        return new Dependency(path, version);
    }

    private static TomlTable table(Path file, TomlParseResult toml, String name) {
        Object value = toml.get(List.of(name));
        if (value == null) return Toml.parse("");
        if (value instanceof TomlTable table) return table;
        throw manifest(file, "[" + name + "] must be a table");
    }

    private static String string(Path file, TomlParseResult toml, List<String> key) {
        if (toml.get(List.of(key.getFirst())) != null && !(toml.get(List.of(key.getFirst())) instanceof TomlTable)) {
            throw manifest(file, "[" + key.getFirst() + "] must be a table");
        }
        Object value = toml.get(key);
        if (value == null || value instanceof String) return (String) value;
        throw manifest(file, String.join(".", key) + " must be a string");
    }

    private static IllegalArgumentException manifest(Path file, String why) {
        return new IllegalArgumentException("E_PACKAGE_MANIFEST: " + file.getParent().getFileName() + "/"
                + file.getFileName() + ": " + why);
    }

    /** The provider of one namespace import. */
    public record Selection(Node owner, Path file) { }

    /**
     * Resolves {@code import SELECTOR from pkg 'SOURCE';} for a file of {@code importer}.
     * {@code source} is a package name, optionally followed by an exported subpath.
     */
    public Selection select(Node importer, String source, String selector) throws IOException {
        int end = source.indexOf('/');
        String name = end < 0 ? source : source.substring(0, end);
        Node owner = importer.dependencies.get(name);
        if (owner == null) {
            throw new IllegalArgumentException("E_PACKAGE_UNDECLARED: '" + name + "' is not in the [dependencies] of '"
                    + importer.name() + "'");
        }
        Manifest manifest = owner.manifest;
        String key = selector;
        if (end >= 0) {
            String subpath = source.substring(end + 1);
            key = selector.equals(DEFAULT) ? null : manifest.exports().get(subpath);
            if (key == null) throw namespace(manifest, "exports no subpath '" + subpath + "'", manifest.exports());
        } else if (!manifest.namespaces().containsKey(selector) && selector.contains(".")) {
            String last = selector.substring(selector.lastIndexOf('.') + 1);
            List<String> matches = manifest.namespaces().keySet().stream()
                    .filter(each -> !each.equals(DEFAULT) && each.substring(each.lastIndexOf('.') + 1).equals(last))
                    .toList();
            if (matches.size() == 1) key = matches.getFirst();
        }
        List<Source> sources = sources(manifest.folder(), owner.config.sharedFolder());
        String entry = manifest.namespaces().get(key);
        if (entry == null && key.equals(DEFAULT)) entry = impliedDefault(manifest, sources);
        if (entry == null) {
            throw namespace(manifest, key.equals(DEFAULT) ? "has no default namespace"
                    : "publishes no namespace '" + key + "'", manifest.namespaces());
        }
        Path file = owner.config.resolveImport(
                manifest.file(), "./" + entry).orElse(null);
        if (file == null) throw namespace(manifest, "is missing '" + entry + "'", manifest.namespaces());
        requireOneFile(manifest, key, entry, sources);
        return new Selection(owner, file);
    }

    private static IllegalArgumentException namespace(Manifest manifest, String why, Map<String, String> published) {
        return new IllegalArgumentException("E_PACKAGE_NAMESPACE: '" + manifest.name() + "' " + why
                + (published.isEmpty() ? "" : "; it has " + String.join(", ", published.keySet())));
    }

    /** {@code scope} is null without a header, "default" for the package root, else the dotted name. */
    private record Source(String path, String scope) { }

    private static String impliedDefault(Manifest manifest, List<Source> sources) {
        List<Source> joined = sources.stream().filter(source -> DEFAULT.equals(source.scope())).toList();
        if (!joined.isEmpty()) return joined.getFirst().path();
        return sources.size() == 1 && sources.getFirst().scope() == null ? sources.getFirst().path() : null;
    }

    /** This compiler links one file per namespace, so a wider scope is refused, not cut short. */
    private static void requireOneFile(Manifest manifest, String key, String entry, List<Source> sources) {
        for (Source source : sources) {
            if (source.path().equals(entry)) {
                if (!key.equals(source.scope()) && !(key.equals(DEFAULT) && source.scope() == null)) {
                    throw namespace(manifest, "publishes '" + entry + "' as '" + key + "', but that file "
                            + (source.scope() == null ? "has no namespace header"
                            : "declares '" + source.scope() + "'"), Map.of());
                }
            } else if (key.equals(source.scope())) {
                throw new IllegalArgumentException("E_PACKAGE_NAMESPACE_UNSUPPORTED: namespace '" + key + "' of '"
                        + manifest.name() + "' spans '" + entry + "' and '" + source.path()
                        + "'; this compiler links one file per namespace. Use 'export pub ... from' in '" + entry + "'");
            }
        }
    }

    /** Namespace headers of the package's own sources, without tests and nested packages. */
    private static List<Source> sources(Path folder, PackageFolder shared) throws IOException {
        List<Source> found = new ArrayList<>();
        collectSources(folder, "", found, shared);
        found.sort(java.util.Comparator.comparing(Source::path));
        return found;
    }

    private static void collectSources(Path folder, String prefix, List<Source> found,
                                       PackageFolder shared) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(folder)) { stream.forEach(entries::add); }
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                if (name.startsWith(".") || name.equals("test") || name.equals("tests")
                        || OresProjectConfig.startsPackage(entry)) {
                    continue;
                }
                collectSources(entry, prefix + name + "/", found, shared);
            } else if (name.endsWith(".atto") && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                if (shared != null && !OresProjectConfig.ATTO_MANIFEST_NAME.equals(shared.owner(entry))) continue;
                if (found.size() >= MAX_SOURCES) {
                    throw new IllegalArgumentException("E_PACKAGE_MANIFEST: more than " + MAX_SOURCES + " sources");
                }
                found.add(new Source(prefix + name, scope(prefix, Files.readString(entry))));
            }
        }
    }

    private static String scope(String prefix, String text) {
        Matcher header = HEADER.matcher(firstStatement(text));
        if (!header.matches()) return null;
        if (header.group(2) != null) return header.group(2).replaceAll("\\s+", "");
        if (header.group(1) == null) return DEFAULT;
        // use default namespace(n): the last n folders.
        String[] folders = prefix.isEmpty() ? new String[0] : prefix.substring(0, prefix.length() - 1).split("/");
        int depth = header.group(1).length() > 2 ? Integer.MAX_VALUE : Integer.parseInt(header.group(1));
        if (depth < 1 || depth > folders.length) return "";
        return String.join(".", List.of(folders).subList(folders.length - depth, folders.length));
    }

    /** Text before the first ';', with each comment as one space. Comments follow the lexer: block comments nest. */
    private static String firstStatement(String text) {
        StringBuilder statement = new StringBuilder();
        int at = text.startsWith("\uFEFF") ? 1 : 0;
        while (at < text.length() && text.charAt(at) != ';' && statement.length() < MAX_HEADER) {
            if (text.startsWith("//", at)) {
                while (at < text.length() && text.charAt(at) != '\n' && text.charAt(at) != '\r') at++;
            } else if (text.startsWith("/*", at)) {
                int depth = 0;
                do {
                    if (text.startsWith("/*", at)) { depth++; at += 2; }
                    else if (text.startsWith("*/", at)) { depth--; at += 2; }
                    else at++;
                } while (depth > 0 && at < text.length());
            } else if (Character.isWhitespace(text.charAt(at))) {
                at++;
            } else {
                statement.append(text.charAt(at++));
                continue;
            }
            if (!statement.isEmpty() && statement.charAt(statement.length() - 1) != ' ') statement.append(' ');
        }
        return statement.toString();
    }
}
