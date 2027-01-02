package dev.oreslang.stdlib;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Loads compiler-owned AttoLang library sources from packaged resources.
 *
 * <p>Canonical core, alloc and std namespaces coexist with closed legacy
 * aliases. The optional actor runtime namespace is reserved separately;
 * unsupported modules must not resolve through ambient project paths.</p>
 */
public final class CoreLibrarySources {
    private static final String CORE_IMPORT_PREFIX = "ores.core/";
    private static final String ATTO_CORE_IMPORT_PREFIX = "atto.core/";
    private static final String ATTO_STD_IMPORT_PREFIX = "atto.std/";
    private static final String CORE_UNIT_PREFIX = "@ores.core/";
    private static final String CORE_RESOURCE_PREFIX = "dev/oreslang/core/";

    private static final String STD_IMPORT_PREFIX = "ores.std/";
    private static final String LEGACY_STD_IMPORT_PREFIX = "std/";
    private static final String STD_UNIT_PREFIX = "@std/";
    private static final String STD_RESOURCE_PREFIX = "dev/oreslang/std/";

    private static final int MAX_SOURCE_BYTES = 1024 * 1024;
    private static final int MAX_IMPORT_PATH_CHARS = 4096;
    private static final int MAX_MODULE_SEGMENTS = 32;

    private static final Set<String> CORE_SOURCES = Set.of(
            "numeric.atto",
            "protocols.atto",
            "collections.atto",
            "ptr.atto",
            "atomic.atto");

    // Preserve the complete existing hosted std registry. New hosted modules
    // remain explicit additions to this closed set.
    // Existing .ores modules migrated byte-for-byte to .atto; only these
    // names support .ores as a compatibility alias (not a second resource).
    private static final Set<String> MIGRATED_STD_STEMS = Set.of(
            "core", "assert", "compute", "trace",
            "http_wire", "actor_persistence", "tensor");

    private static final Set<String> STD_SOURCES = Set.of(
            "core.atto", "testing.ores", "assert.atto", "trace.atto", "telemetry.atto",
            "http_wire.atto", "compute.atto", "db/sqlite.atto", "fs.atto",
            "actor_persistence.atto",
            "otp/supervisor.ores",
            "bounds.atto",
            "text.atto",
            "layout_policy.atto",
            "region_policy.atto",
            "dense_index.atto",
            "actor_result_policy.atto",
            "task_parallel_policy.atto",
            "cpu_budget_policy.atto",
            "source_budget_policy.atto",
            "cooperation_policy.atto",
            "http_response_phase_policy.atto",
            "admission_deadline_policy.atto",
            "env.atto",
            "task.atto",
            "time.atto",
            "channel.atto",
            "process.atto", "process_policy.atto",
            "http.atto",
            "sync.atto", "path_lexical.atto",
            "telemetry_otlp.atto",
            "metrics.atto", "json.atto", "zorde.atto",
            "tensor.atto");

    /**
     * Source units that ship under {@code stdlib/} but that no {@code std/}
     * import selects: vendored shared units, guest fixtures, and policies used
     * by relative path. Making one importable means moving it to
     * {@link #STD_SOURCES}. Both sets are closed, so a new file must pick one.
     */
    private static final Set<String> UNSELECTABLE_STD_SOURCES = Set.of(
            "actor/future.atto",
            "actor/guest_namespace_only.atto",
            "actor/policy.atto",
            "actor_event_sourcing.atto",
            "actors/durable_actors.atto",
            "analysis/layout_advice.atto",
            "behavior/statechart.ores",
            "core/atomic.atto",
            "core/borrow_ranges.atto",
            "core/byte_budget.atto",
            "core/convert.atto",
            "core/fmt.atto",
            "core/ptr.atto",
            "core/budget_growth_v2.atto",
            "core/html_text_width_v1.atto",
            "core/utf8_width_v1.atto",
            "index_bounds.atto",
            "log_sink.atto",
            "net/http3_frames.atto",
            "net/http_policy.atto",
            "net/pool_expiry_policy.atto",
            "net/quic_varint.atto",
            "net/tcp_policy.atto",
            "net/udp.atto",
            "net/udp_loopback.atto",
            "net/udp_stream_budget.atto",
            "perf_ids.atto",
            "policy/alloc/arena_lifecycle.atto",
            "policy/core/arena_limits.atto",
            "replay_stream.atto",
            "std/collections.atto",
            "std/compute.atto",
            "std/fs_api_policy.atto",
            "std/fs_io_policy.atto",
            "std/fs_path_policy.atto",
            "std/fs_text_policy.atto",
            "std/http_response_policy.atto",
            "std/io.atto",
            "std/quic.atto",
            "std/reflect.atto",
            "std/stream_watermarks.atto",
            "std/websocket.atto");

    private CoreLibrarySources() { }

    // ---------------------------------------------------------------------
    // Layered core/alloc/std v1 libraries (atto-spec
    // language/core-alloc-std-libraries-v1.md). Canonical selector is
    // "<layer>/<unit>"; "atto.<layer>/<unit>" and a ".atto" suffix are aliases.
    // Sources are packaged from library/<layer>/<unit>.atto.

    /** Library layers: freestanding core, allocator-backed alloc, hosted std, and actors. */
    public enum Layer { CORE, ALLOC, STD, ACTOR;
        public String label() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    /** One resolved compiler-owned library unit. */
    public record LibraryUnit(Layer layer, String name, String resource,
                              String unitId, String fileName) { }

    private static final String LIB_RESOURCE_PREFIX = "dev/oreslang/lib/";

    /**
     * Every file that vendor/atto-stdlib/lock.json pins from atto-common-source, as
     * {@code <layer>/<path>}. Programs import it as {@code atto.<layer>/<path>} and get
     * the original text. {@link #V1_UNITS} and the older modules keep their names.
     */
    private static final class Shared {
        private static final String RESOURCE_PREFIX = "dev/oreslang/shared/";
        private static final Set<String> UNITS = read();

        private static Set<String> read() {
            try {
                Set<String> units = new java.util.TreeSet<>();
                var sources = java.util.regex.Pattern
                        .compile("\"source\": \"stdlib/([a-z0-9_/]+)\\.atto\"")
                        .matcher(readPackagedSource(RESOURCE_PREFIX + "lock.json", "the shared library lock"));
                while (sources.find()) units.add(sources.group(1));
                if (units.isEmpty()) throw new IllegalStateException("the shared library lock names no files");
                return java.util.Collections.unmodifiableSet(units);
            } catch (IOException unreadable) {
                throw new java.io.UncheckedIOException(unreadable);
            }
        }
    }

    /** The names of all shared library files, such as {@code core/math}. */
    public static Set<String> sharedUnitNames() {
        return Shared.UNITS;
    }

    private static final java.util.Map<Layer, Set<String>> V1_UNITS = java.util.Map.of(
            Layer.CORE, Set.of("num", "cmp", "slice", "iter", "ordering", "collection", "io", "option", "result", "mem", "range", "cell", "contracts", "utf8_width_v1", "budget_growth_v2", "html_text_width_v1"),
            Layer.ALLOC, Set.of("box", "vec", "string", "arena", "heap", "region", "bitset", "linked_list", "map", "allocator", "arc", "drop", "pool", "set", "weak", "actor_heap", "deque", "slab", "aligned", "secure", "stats", "json", "budget_growth_v2"),
            Layer.STD, Set.of("io", "path", "future", "stream", "timer", "observable", "html_text_width_v1", "json_text_object"),
            Layer.ACTOR, Set.of());

    /** OS family for platform-variant units (std/path). */
    public static boolean targetIsWindows() {
        String selected = System.getProperty("atto.target.os");
        if (selected == null) selected = System.getenv("ATTO_TARGET_OS");
        if (selected == null) selected = System.getProperty("os.name", "");
        return selected.toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }

    private static final Set<String> MOVED_CORE_IMPORTS = Set.of(
            "ores.core/slice", "ores.core/slice.atto", "ores.core/iter", "ores.core/iter.atto",
            "ores.core/math", "ores.core/math.atto", "ores.core/hash", "ores.core/hash.atto",
            "ores.core/cell", "ores.core/cell.atto",
            "ores.core/error", "ores.core/error.atto",
            "ores.core/borrow_admission", "ores.core/borrow_admission.atto");

    /** These need no operating system, so they moved from std to alloc. Old imports still work. */
    private static final Set<String> MOVED_TO_ALLOC = Set.of("db_pool", "data_pool");

    /**
     * For these, std.x and atto.std/x give the shared module, and std/x the older module of
     * this compiler: an Assert whose functions answer with a bool, and the compute descriptors.
     */
    private static final Set<String> SHARED_BEFORE_OLDER = Set.of(
            "atto.std/assert", "atto.std/assert.atto", "atto.std/compute", "atto.std/compute.atto");

    private static String movedToAlloc(String importPath) {
        for (String prefix : new String[]{"std/", "atto.std/", "ores.std/"}) {
            if (!importPath.startsWith(prefix)) continue;
            String stem = importPath.substring(prefix.length());
            if (stem.endsWith(".atto")) stem = stem.substring(0, stem.length() - ".atto".length());
            return MOVED_TO_ALLOC.contains(stem) ? stem : null;
        }
        return null;
    }

    private record Selector(Layer layer, String rest, boolean v1Root) { }

    private static Selector selector(String importPath) {
        if (importPath == null) return null;
        // These modules moved into the registry. Their old import names still work.
        if (MOVED_CORE_IMPORTS.contains(importPath)) {
            return new Selector(Layer.CORE, importPath.substring(CORE_IMPORT_PREFIX.length()), true);
        }
        String moved = movedToAlloc(importPath);
        if (moved != null) return new Selector(Layer.ALLOC, moved, true);
        String[][] prefixes = {
                // AttoLang names only: no other ores.* name selects a v1 unit.
                {"atto.core/", "CORE", "1"}, {"core/", "CORE", "1"},
                {"atto.alloc/", "ALLOC", "1"}, {"alloc/", "ALLOC", "1"},
                {"atto.std/", "STD", "1"}, {"std/", "STD", "0"},
                {"atto.actor/", "ACTOR", "1"}};
        for (String[] prefix : prefixes) {
            if (importPath.startsWith(prefix[0])) {
                return new Selector(Layer.valueOf(prefix[1]),
                        importPath.substring(prefix[0].length()), prefix[2].equals("1"));
            }
        }
        return null;
    }

    private static String v1Stem(String rest) {
        String stem = rest.endsWith(".atto") ? rest.substring(0, rest.length() - 5) : rest;
        return stem.matches("[a-z][a-z0-9_]{0,63}") ? stem : null;
    }

    /** The name of a shared file that {@link #V1_UNITS} does not have, or null. */
    private static String sharedName(Layer layer, String rest) {
        String stem = rest.endsWith(".atto") ? rest.substring(0, rest.length() - 5) : rest;
        String name = layer.label() + "/" + stem;
        return !V1_UNITS.get(layer).contains(stem) && Shared.UNITS.contains(name) ? name : null;
    }

    /**
     * True when the import names the layered v1 registry. The v1 roots
     * (core/, alloc/, atto.*) always do, so unknown units fail closed there;
     * the shared legacy roots (std/, ores.core/, ores.std/) do only for v1
     * unit names, preserving every existing legacy module.
     */
    public static boolean isLayeredLibraryImport(String importPath) {
        Selector selected = selector(importPath);
        if (selected == null) return false;
        String stem = v1Stem(selected.rest());
        boolean v1 = stem != null && V1_UNITS.get(selected.layer()).contains(stem);
        if (selected.v1Root()) {
            // atto.core/<x> and atto.std/<x> also name every pre-v1 legacy
            // module that is not a v1 unit (e.g. atto.std/trace).
            return v1 || !legacyHasAttoAlias(importPath);
        }
        if (!v1) return sharedName(selected.layer(), selected.rest()) != null && !STD_SOURCES.contains(
                selected.rest().endsWith(".atto") ? selected.rest() : selected.rest() + ".atto");
        // A module that already exists in the legacy registry keeps winning
        // on the shared legacy roots, so existing ores.core/std modules with a
        // v1 name are never shadowed.
        Set<String> legacy = selected.layer() == Layer.CORE ? CORE_SOURCES : STD_SOURCES;
        return !legacy.contains(stem + ".atto") && !legacy.contains(stem + ".ores");
    }

    /**
     * True when the import names compiler-owned canonical .atto source (a
     * layered unit or a legacy ores.core/std module stored as .atto). Such
     * units run under the same checked-i64 profile as a .atto importer.
     */
    public static boolean isCompilerOwnedAttoImport(String importPath) {
        if (isLayeredLibraryImport(importPath)) return true;
        try {
            if (isOresCoreImport(importPath)) return canonicalCoreRelativePath(importPath).endsWith(".atto");
            if (isStdImport(importPath)) return canonicalStdRelativePath(importPath).endsWith(".atto");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        return false;
    }

    /** True for an {@code atto.std/<x>} module that is compiler-owned .atto source outside the layered registry. */
    public static boolean isCompilerOwnedAttoStdModule(String importPath) {
        return importPath.startsWith("atto.std/") && !isLayeredLibraryImport(importPath)
                && isCompilerOwnedAttoImport(importPath);
    }

    /** atto.core/<x> or atto.std/<x> naming an existing legacy module. */
    private static boolean legacyHasAttoAlias(String importPath) {
        if (SHARED_BEFORE_OLDER.contains(importPath)) return false;
        try {
            if (importPath.startsWith("atto.core/"))
                return CORE_SOURCES.contains(canonicalCoreRelativePath(importPath));
            if (importPath.startsWith("core/"))
                return CORE_SOURCES.contains(canonicalCoreRelativePath("atto." + importPath));
            if (importPath.startsWith("atto.std/"))
                return STD_SOURCES.contains(canonicalStdRelativePath(importPath));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        return false;
    }

    /** Resolve a layered selector or throw a fail-closed diagnostic. */
    public static LibraryUnit libraryUnit(String importPath) {
        Selector selected = selector(importPath);
        if (selected == null) {
            throw new IllegalArgumentException("not a compiler-owned library import: " + importPath);
        }
        String stem = v1Stem(selected.rest());
        String shared = sharedName(selected.layer(), selected.rest());
        if (shared != null) {
            String file = shared.substring(shared.lastIndexOf('/') + 1) + ".atto";
            return new LibraryUnit(selected.layer(), shared.substring(shared.indexOf('/') + 1),
                    Shared.RESOURCE_PREFIX + shared + ".atto", "@atto." + shared + ".atto", file);
        }
        if (stem == null || !V1_UNITS.get(selected.layer()).contains(stem)) {
            throw new IllegalArgumentException("unknown compiler-owned atto."
                    + selected.layer().label() + " module '" + importPath + "' (" + selected.layer().label()
                    + "." + selected.rest().replace('/', '.') + " is not registered)");
        }
        String file = stem;
        if (selected.layer() == Layer.STD && stem.equals("path")) {
            file = targetIsWindows() ? "path_windows" : "path_posix";
        }
        // The pure sizing policies now belong to core. Preserve their former
        // alloc/std selector aliases while registering one core identity.
        Layer layer = stem.equals("budget_growth_v2") || stem.equals("html_text_width_v1")
                ? Layer.CORE : selected.layer();
        String relative = layer.label() + "/" + file + ".atto";
        return new LibraryUnit(layer, stem, LIB_RESOURCE_PREFIX + relative,
                "@atto." + relative, file + ".atto");
    }

    public static String librarySource(LibraryUnit unit) throws IOException {
        return readPackagedSource(unit.resource(), unit.layer().label() + "/" + unit.name());
    }

    private static final java.util.regex.Pattern MODULE_HEADER =
            java.util.regex.Pattern.compile("(?m)^\\s*(?:pub\\s+)?define\\s+(?:pub\\s+)?module\\s+([A-Za-z0-9_.]+)");

    private static final java.util.Map<String, Boolean> OTHER_MODULE_NAME = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether a registered unit calls its modules something other than the unit,
     * as std.task does with {@code task_api}. Such a unit has no module that
     * {@code import task from std.task;} could select, only a namespace.
     */
    public static boolean namesItsModuleDifferently(String importPath) {
        return OTHER_MODULE_NAME.computeIfAbsent(importPath, path -> {
            String source;
            try {
                if (isLayeredLibraryImport(path)) source = linkedLibrarySource(libraryUnit(path));
                else if (isStdImport(path)) source = source(path);
                else if (isOresCoreImport(path)) source = oresCoreSource(path);
                else return false;
            } catch (IllegalArgumentException | IOException unknown) {
                return false; // the linker reports an unknown unit
            }
            String unit = path.substring(path.lastIndexOf('/') + 1);
            var modules = MODULE_HEADER.matcher(source);
            boolean any = false;
            while (modules.find()) {
                if (modules.group(1).equals(unit)) return false;
                any = true;
            }
            return any;
        });
    }

    /** Extensions and methods outside their class must stay at the top of the file. */
    private static final java.util.regex.Pattern STAYS_A_FILE =
            java.util.regex.Pattern.compile("(?m)^\\s*(pub )?(define (pub )?module|extension|mtd \\()");

    /**
     * The source that the linker reads. `import module x from "atto.core/x"` also names a
     * library file that declares no module, so such a file becomes the module x. The added
     * words share a line with the first declaration, so positions keep their line.
     * A file that cannot be a module is still imported by class or function name.
     */
    public static String linkedLibrarySource(LibraryUnit unit) throws IOException {
        String source = librarySource(unit);
        String name = unit.fileName().substring(0, unit.fileName().length() - ".atto".length());
        // `types` is a word of the import syntax, so it cannot name a module.
        if (name.equals("types") || STAYS_A_FILE.matcher(source).find()
                || source.contains("import module " + name + " ")) return source;
        int at = 0;
        while (at < source.length()) {
            int end = source.indexOf('\n', at) + 1;
            String line = source.substring(at, end == 0 ? source.length() : end).strip();
            if (!line.isEmpty() && !line.startsWith("//") && !line.startsWith("import ")) break;
            if (end == 0) return source;
            at = end;
        }
        return source.substring(0, at) + "define module " + name + " as " + source.substring(at) + "\nend\n";
    }

    // ---- alloc layer convenience API (layered registry backed) ----------

    /** True for any atto.alloc/ or alloc/ selector. */
    public static boolean isAllocImport(String importPath) {
        return importPath != null
                && (importPath.startsWith("atto.alloc/") || importPath.startsWith("alloc/"));
    }

    private static LibraryUnit allocUnit(String importPath) {
        LibraryUnit unit = libraryUnit(importPath);
        if (unit.layer() != Layer.ALLOC && !(isAllocImport(importPath) && unit.name().equals("budget_growth_v2"))) {
            throw new IllegalArgumentException("not a compiler-owned atto.alloc module: " + importPath);
        }
        return unit;
    }

    public static String allocSource(String importPath) throws IOException {
        return librarySource(allocUnit(importPath));
    }

    public static String allocUnitId(String importPath) {
        return allocUnit(importPath).unitId();
    }

    public static String allocFileName(String importPath) {
        return allocUnit(importPath).fileName();
    }

    /** Registered alloc units as "<unit>.atto". */
    public static Set<String> packagedAllocPaths() {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (String unit : V1_UNITS.get(Layer.ALLOC)) out.add(unit + ".atto");
        return java.util.Collections.unmodifiableSet(out);
    }

    public static String attoAllocSource(String importPath) throws IOException { return allocSource(importPath); }
    public static String attoAllocUnitId(String importPath) { return allocUnitId(importPath); }
    public static String attoAllocFileName(String importPath) { return allocFileName(importPath); }
    public static Set<String> packagedAttoAllocPaths() { return packagedAllocPaths(); }

    /**
     * The graph linker must never treat reserved library names as ordinary
     * supplied source paths, or accept a caller-provided resolver mapping to an
     * unrelated source unit. Only identities registered by this compiler can be
     * bound. Null denotes a non-reserved import. This checks identity, not byte
     * provenance: the runtime loader still supplies content from this registry.
     */
    public static String requiredRegisteredBuiltinUnitId(String importPath) {
        Objects.requireNonNull(importPath, "importPath");
        if (isLayeredLibraryImport(importPath)) {
            return libraryUnit(importPath).unitId();
        }
        if (isStdImport(importPath)) {
            String relative = canonicalStdRelativePath(importPath);
            if (!STD_SOURCES.contains(relative)) {
                throw new IllegalArgumentException(
                        "unregistered compiler-owned std import: " + importPath);
            }
            return unitId(importPath);
        }
        if (isOresCoreImport(importPath)) {
            String relative = canonicalCoreRelativePath(importPath);
            if (!CORE_SOURCES.contains(relative)) {
                throw new IllegalArgumentException(
                        "unregistered compiler-owned core import: " + importPath);
            }
            return oresCoreUnitId(importPath);
        }
        if (isReservedOresLibraryImport(importPath)) {
            throw new IllegalArgumentException(
                    "unregistered reserved compiler-library identity: " + importPath);
        }
        return null;
    }

    /** Hosted std and actor are siblings in atto-common-source's library graph. */
    public static boolean layerMayDependOn(Layer importer, Layer dependency) {
        Objects.requireNonNull(dependency, "dependency");
        return switch (importer) {
            case CORE -> dependency == Layer.CORE;
            case ALLOC -> dependency == Layer.CORE || dependency == Layer.ALLOC;
            case STD, ACTOR -> dependency == Layer.CORE || dependency == Layer.ALLOC
                    || dependency == importer;
        };
    }

    /** Canonical freestanding library namespace. */
    public static boolean isOresCoreImport(String importPath) {
        if (importPath == null) return false;
        String normalized = importPath.replace('\\', '/');
        return normalized.startsWith(CORE_IMPORT_PREFIX) || normalized.startsWith(ATTO_CORE_IMPORT_PREFIX)
                // core/<x> shorthand for a legacy core module that is not a v1 unit.
                || (normalized.startsWith("core/") && legacyHasAttoAlias(normalized));
    }

    /** Canonical hosted namespace plus the temporary legacy std/* spelling. */
    public static boolean isStdImport(String importPath) {
        if (importPath == null) return false;
        String normalized = importPath.replace('\\', '/');
        return normalized.startsWith(STD_IMPORT_PREFIX)
                || normalized.startsWith(ATTO_STD_IMPORT_PREFIX)
                || normalized.startsWith(LEGACY_STD_IMPORT_PREFIX);
    }

    /**
     * Compatibility for existing Java callers that used "core import" to mean
     * the old std/* compiler-owned registry.
     */
    @Deprecated(forRemoval = false)
    public static boolean isCoreImport(String importPath) {
        return isStdImport(importPath);
    }

    /** Reserve canonical library roots before filesystem/ORESLANG_PATH fallback. */
    public static boolean isReservedOresLibraryImport(String importPath) {
        if (importPath == null) return false;
        String normalized = importPath.replace('\\', '/');
        for (String root : new String[] {"ores.core", "ores.std", "atto.core", "atto.alloc", "atto.std", "atto.actor", "atto.runtime.actor", "alloc"}) {
            if (normalized.equals(root) || normalized.startsWith(root + "/")) return true;
        }
        // Bare layer names are never package or project selectors, and a
        // dotted namespace under a layer root (std.http) is still reserved:
        // namespace names use '.', file paths '/'.
        if (normalized.equals("core") || normalized.equals("std")) return true;
        for (String root : new String[] {"core.", "alloc.", "std.", "atto."}) {
            if (normalized.startsWith(root)) return true;
        }
        return false;
    }

    public static Set<String> packagedCorePaths() {
        return CORE_SOURCES;
    }

    public static String oresCoreUnitId(String importPath) {
        String relative = canonicalCoreRelativePath(importPath);
        if (!CORE_SOURCES.contains(relative)) {
            throw new IllegalArgumentException(
                    "unknown compiler-owned ores.core module: " + importPath);
        }
        // Linked code-unit identity remains stable during the source migration.
        return CORE_UNIT_PREFIX + (relative.equals("numeric.atto") ? "numeric.ores" : relative);
    }

    public static String oresCoreFileName(String importPath) {
        return fileNameFromRelative(canonicalCoreRelativePath(importPath));
    }

    public static String oresCoreSource(String importPath) throws IOException {
        String relative = canonicalCoreRelativePath(importPath);
        if (!CORE_SOURCES.contains(relative)) {
            throw new IllegalArgumentException(
                    "unknown compiler-owned ores.core module: " + importPath);
        }
        return readPackagedSource(CORE_RESOURCE_PREFIX + relative, importPath);
    }

    public static Set<String> packagedSourcePaths() {
        return STD_SOURCES;
    }

    /** Packaged under {@code stdlib/}, but not selectable by a {@code std/} import. */
    public static Set<String> unselectableSourcePaths() {
        return UNSELECTABLE_STD_SOURCES;
    }

    /** Hosted std identity remains stable while public imports migrate. */
    public static String unitId(String importPath) {
        String relative = canonicalStdRelativePath(importPath);
        if (!STD_SOURCES.contains(relative)) {
            throw unknownStdModule(importPath);
        }
        if (relative.endsWith(".atto") && MIGRATED_STD_STEMS.contains(
                relative.substring(0, relative.length() - ".atto".length()))) {
            relative = relative.substring(0, relative.length() - ".atto".length()) + ".ores";
        }
        return STD_UNIT_PREFIX + relative;
    }

    private static IllegalArgumentException unknownStdModule(String importPath) {
        if (importPath.startsWith(LEGACY_STD_IMPORT_PREFIX)) {
            return new IllegalArgumentException(
                    "unknown compiler-owned atto.std module '" + importPath
                            + "' (unknown Oreslang core-library module: " + importPath + ")");
        }
        return new IllegalArgumentException(
                "unknown compiler-owned ores.std module: " + importPath);
    }

    public static String source(String importPath) throws IOException {
        String relative = canonicalStdRelativePath(importPath);
        if (!STD_SOURCES.contains(relative)) {
            throw unknownStdModule(importPath);
        }
        return readPackagedSource(STD_RESOURCE_PREFIX + relative, importPath);
    }

    public static String fileName(String importPath) {
        return fileNameFromRelative(canonicalStdRelativePath(importPath));
    }

    private static String canonicalCoreRelativePath(String importPath) {
        Objects.requireNonNull(importPath, "importPath");
        if (importPath.startsWith(ATTO_CORE_IMPORT_PREFIX)) {
            importPath = CORE_IMPORT_PREFIX + importPath.substring(ATTO_CORE_IMPORT_PREFIX.length());
        } else if (importPath.startsWith("core/")) {
            importPath = CORE_IMPORT_PREFIX + importPath.substring("core/".length());
        }
        if (!importPath.startsWith(CORE_IMPORT_PREFIX)) {
            throw new IllegalArgumentException(
                    "core imports must start with 'atto.core/': " + importPath);
        }
        // Compiler-owned guest modules use canonical .atto bytes; the legacy
        // .ores spelling of a migrated core module is an explicit closed alias
        // to the same unit (no ambient file-system or extension probing).
        String relative = canonicalPathBody(importPath, CORE_IMPORT_PREFIX, CORE_SOURCES);
        if (relative.equals("numeric.ores")) return "numeric.atto";
        if (relative.equals("protocols.ores")) return "protocols.atto";
        return relative;
    }

    private static String canonicalStdRelativePath(String importPath) {
        Objects.requireNonNull(importPath, "importPath");
        if (importPath.startsWith(ATTO_STD_IMPORT_PREFIX)) {
            return canonicalMigratedStdPath(
                    canonicalPathBody(importPath, ATTO_STD_IMPORT_PREFIX, STD_SOURCES));
        }
        if (importPath.startsWith(STD_IMPORT_PREFIX)) {
            String relative = canonicalMigratedStdPath(
                    canonicalPathBody(importPath, STD_IMPORT_PREFIX, STD_SOURCES));
            // Do not add new modules to the legacy ores.std namespace.
            if (relative.equals("process.atto") || relative.equals("process_policy.atto")) {
                throw new IllegalArgumentException(
                        "Atto process modules use 'std/' or 'atto.std/', not 'ores.std/': " + importPath);
            }
            return relative;
        }
        if (importPath.startsWith(LEGACY_STD_IMPORT_PREFIX)) {
            return canonicalMigratedStdPath(
                    canonicalPathBody(importPath, LEGACY_STD_IMPORT_PREFIX, STD_SOURCES));
        }
        throw new IllegalArgumentException(
                "hosted std imports must start with 'atto.std/' or 'std/': " + importPath);
    }

    private static String canonicalMigratedStdPath(String relative) {
        // Only already-shipped modules have legacy .ores aliases. New .atto
        // modules, such as bounds, must still reject unapproved .ores suffixes.
        if (relative.endsWith(".ores")) {
            String stem = relative.substring(0, relative.length() - ".ores".length());
            if (MIGRATED_STD_STEMS.contains(stem)) return stem + ".atto";
        }
        return relative;
    }

    private static String canonicalPathBody(String importPath, String prefix, Set<String> registry) {
        if (importPath.length() > MAX_IMPORT_PATH_CHARS) {
            throw new IllegalArgumentException("Oreslang library import path is too long");
        }
        if (importPath.indexOf('\\') >= 0
                || importPath.indexOf('\0') >= 0
                || importPath.startsWith("/")
                || importPath.contains("//")) {
            throw new IllegalArgumentException(
                    "invalid Oreslang library import path: " + importPath);
        }

        String raw = importPath.substring(prefix.length());
        // Respect explicit legacy and canonical suffixes.
        String explicitSuffix = raw.endsWith(".atto") ? ".atto"
                : raw.endsWith(".ores") ? ".ores" : null;
        if (explicitSuffix != null) {
            raw = raw.substring(0, raw.length() - explicitSuffix.length());
        }
        if (raw.isBlank()) {
            throw new IllegalArgumentException("Oreslang library import must name a module");
        }

        String[] segments = raw.split("/", -1);
        if (segments.length > MAX_MODULE_SEGMENTS) {
            throw new IllegalArgumentException("Oreslang library import nesting is too deep");
        }
        List<String> normalized = new ArrayList<>(segments.length);
        for (String segment : segments) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException(
                        "Oreslang library import may not traverse directories: " + importPath);
            }
            if (!segment.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) {
                throw new IllegalArgumentException(
                        "invalid Oreslang library path segment '" + segment + "': " + importPath);
            }
            normalized.add(segment);
        }
        String stem = String.join("/", normalized);
        if (explicitSuffix != null) {
            return stem + explicitSuffix;
        }
        String canonical = stem + ".atto";
        return registry.contains(canonical) ? canonical : stem + ".ores";
    }

    private static String fileNameFromRelative(String relative) {
        int slash = relative.lastIndexOf('/');
        return slash < 0 ? relative : relative.substring(slash + 1);
    }

    private static String readPackagedSource(String resource, String importPath) throws IOException {
        ClassLoader loader = CoreLibrarySources.class.getClassLoader();
        URL unique = CoreLibrarySources.class.getResource("/" + resource);
        if (unique == null) {
            throw new IllegalArgumentException(
                    "unknown compiler-owned Oreslang library module: " + importPath);
        }

        // Packaged libraries are compiler authority. A duplicate classpath
        // resource must never silently select user-controlled source.
        Enumeration<URL> matches = loader.getResources(resource);
        while (matches.hasMoreElements()) {
            URL candidate = matches.nextElement();
            if (!candidate.toExternalForm().equals(unique.toExternalForm())) {
                throw new SecurityException(
                        "duplicate packaged Oreslang library resource: " + importPath);
            }
        }

        try (InputStream input = unique.openStream()) {
            byte[] bytes = input.readNBytes(MAX_SOURCE_BYTES + 1);
            if (bytes.length > MAX_SOURCE_BYTES) {
                throw new IllegalStateException(
                        "Oreslang library module exceeds " + MAX_SOURCE_BYTES
                                + " bytes: " + importPath);
            }
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
            } catch (CharacterCodingException invalidUtf8) {
                throw new IllegalArgumentException(
                        "packaged Oreslang library module contains invalid UTF-8: " + importPath,
                        invalidUtf8);
            }
        }
    }
}
