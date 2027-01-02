package dev.oreslang.compiler;

import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.RuntimeParkingLoanGraph;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * File-granular incremental compiler.
 *
 * Each source file is an independently versioned compilation/code unit.
 * Source edits always rebuild their own unit. Importers rebuild only when the
 * dependency's exported ABI digest changes, so implementation-only edits stay
 * local while public contract changes invalidate the necessary dependents.
 */
public final class IncrementalCompiler {
    private final Map<String, CompiledUnit> cache = new LinkedHashMap<>();
    // Never reuse a legacy-checked unit as strict-AOT source admission evidence.
    private final Map<String, CompiledUnit> strictAttoCache = new LinkedHashMap<>();
    // Parsing is separate from type/borrow admission. Cached expanded syntax
    // may be reused, but checked units must still honor current import ABI.
    // Strict-Atto and legacy parsing must never share cache entries.
    private final Map<String, ParsedUnit> parsedCache = new LinkedHashMap<>();
    private final Map<String, ParsedUnit> strictAttoParsedCache = new LinkedHashMap<>();
    // Include the imported declaration identity, not only resolved source IDs:
    // swapping {left} for {right} within the same provider also invalidates
    // re-exports and all downstream typed assumptions.
    private final Map<String, List<ImportBinding>> importBindingCache = new LinkedHashMap<>();
    private final Map<String, List<ImportBinding>> strictAttoImportBindingCache = new LinkedHashMap<>();
    private record ImportBinding(Ast.ImportDecl declaration, String resolvedTarget) { }
    private PackageLayout legacyLayout = PackageLayout.NONE;
    private PackageLayout strictLayout = PackageLayout.NONE;

    // One immutable observation per committed transaction. Writers still own
    // the compiler monitor: observation never grants AST or admission authority.
    private volatile CacheObservation observation =
            new CacheObservation(0, Map.of(), Map.of());

    public record UnitObservation(String sourceDigest, String abiDigest,
                                  String packageId, String namespace,
                                  Set<String> dependencies) {
        public UnitObservation {
            dependencies = Set.copyOf(dependencies);
        }
    }

    public record CacheObservation(long revision,
                                   Map<String, UnitObservation> legacy,
                                   Map<String, UnitObservation> strict) {
        public CacheObservation {
            legacy = Map.copyOf(legacy);
            strict = Map.copyOf(strict);
        }
    }

    /** Detached metadata only; a single volatile read, without the compiler monitor. */
    public CacheObservation observeCache() {
        return observation;
    }

    // Called under the writer monitor, before mutating any committed cache.
    private CacheObservation prepareObservation(boolean strictAtto,
                                                Map<String, CompiledUnit> next) {
        var metadata = new LinkedHashMap<String, UnitObservation>();
        next.forEach((id, unit) -> metadata.put(id, new UnitObservation(
                unit.sourceDigest(), unit.abiDigest(), unit.packageId(),
                unit.namespace(), unit.dependencies())));
        CacheObservation prior = observation;
        long revision = Math.incrementExact(prior.revision());
        return strictAtto
                ? new CacheObservation(revision, prior.legacy(), metadata)
                : new CacheObservation(revision, metadata, prior.strict());
    }

    // Raw AST is the input to semantic analysis (which expands annotations
    // itself). The expanded AST is used for graph linking and ABI indexing.
    // Both are immutable source-derived facts, never checked/borrow-authority.
    private record ParsedUnit(
            String sourceDigest, Ast.Program rawProgram, Ast.Program program) { }

    public synchronized BuildResult compile(Map<String, String> sources) {
        return compile(sources, Map.of());
    }

    public synchronized BuildResult compile(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions) {
        return compileWithProfile(sources, importResolutions, false, PackageLayout.NONE);
    }

    /**
     * Package-aware build: units under a package root share that package's
     * identity, and a unit without a namespace header takes its folder-path
     * namespace (see {@link PackageLayout}).
     */
    public synchronized BuildResult compile(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions,
            PackageLayout packageLayout) {
        return compileWithProfile(sources, importResolutions, false, packageLayout);
    }

    /**
     * Full-graph strict AttoLang front-end admission, not machine-code emission.
     * Every supplied unit is parsed under the same profile. Imported external
     * units with no supplied strict source are rejected, not trusted by name.
     */
    public synchronized BuildResult compileStrictAtto(Map<String, String> sources) {
        return compileStrictAtto(sources, Map.of());
    }

    public synchronized BuildResult compileStrictAtto(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions) {
        return compileWithProfile(sources, importResolutions, true, PackageLayout.NONE);
    }

    /** Strict package-aware admission uses an explicit layout, never ambient legacy state. */
    public synchronized BuildResult compileStrictAtto(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions,
            PackageLayout packageLayout) {
        return compileWithProfile(sources, importResolutions, true, packageLayout);
    }

    private BuildResult compileWithProfile(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions,
            boolean strictAtto,
            PackageLayout layout) {
        return compileWithProfile(sources, importResolutions, strictAtto, layout, null);
    }

    /** Fresh, source-linked runtime build. Keep executable parking evidence
     * out of the ordinary incremental cache and artifact compiler. */
    public static BuildResult compileLinkedSuspendingStdio(
            Map<String, String> sources, Map<String, Map<String, String>> importResolutions,
            boolean strictAtto, PackageLayout layout, String entry) {
        String normalized = normalizeUnitId(entry);
        if (!normalized.endsWith(".atto"))
            throw new IllegalArgumentException("linked buffered stdio needs a canonical .atto entry");
        return new IncrementalCompiler().compileWithProfile(sources, importResolutions, strictAtto, layout, normalized);
    }

    /**
     * Fresh offline source-only build. A graph with no nominal inheritance
     * admits exact method return provenance unavailable to open-world callers.
     * The offline lowerer must still verify every reachable operation.
     */
    public static BuildResult compileStrictAttoForStaticAot(
            Map<String, String> sources, Map<String, Map<String, String>> importResolutions,
            PackageLayout layout) {
        return new IncrementalCompiler().compileWithProfile(sources, importResolutions, true, layout, null, true);
    }

    private BuildResult compileWithProfile(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions,
            boolean strictAtto,
            PackageLayout layout, String bufferedStdioEntry) {
        return compileWithProfile(sources, importResolutions, strictAtto, layout, bufferedStdioEntry, false);
    }

    private BuildResult compileWithProfile(
            Map<String, String> sources,
            Map<String, Map<String, String>> importResolutions,
            boolean strictAtto,
            PackageLayout layout, String bufferedStdioEntry, boolean staticAot) {
        if (layout == null) throw new IllegalArgumentException("package layout cannot be null");
        if (sources == null) throw new IllegalArgumentException("sources cannot be null");
        if (importResolutions == null) throw new IllegalArgumentException("import resolutions cannot be null");
        Map<String, CompiledUnit> selectedCache = strictAtto ? strictAttoCache : cache;
        Map<String, ParsedUnit> selectedParsedCache =
                strictAtto ? strictAttoParsedCache : parsedCache;
        Map<String, List<ImportBinding>> selectedBindingCache =
                strictAtto ? strictAttoImportBindingCache : importBindingCache;
        boolean sameLayout = layout.equals(strictAtto ? strictLayout : legacyLayout);
        // Layout changes cannot reuse old ASTs or checked units, but retain the
        // committed snapshot until the new layout passes all admission checks.
        Map<String, Map<String, String>> normalizedImportResolutions =
                normalizeImportResolutions(importResolutions);
        if (sources.isEmpty()) {
            if (!normalizedImportResolutions.isEmpty())
                throw new IllegalArgumentException("import resolutions require a nonempty source inventory");
            // The input map is a complete source snapshot, including removals.
            // A later re-add must not reuse a checked result for deleted files.
            CacheObservation published = prepareObservation(strictAtto, Map.of());
            BuildResult result = new BuildResult(Map.of(), Set.of(), Set.of(), List.of(), Set.of());
            selectedCache.clear();
            selectedParsedCache.clear();
            selectedBindingCache.clear();
            if (strictAtto) strictLayout = layout; else legacyLayout = layout;
            observation = published;
            return result;
        }

        LinkedHashMap<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            String id = normalizeUnitId(entry.getKey());
            if (entry.getValue() == null)
                throw new IllegalArgumentException("source unit cannot be null: '" + id + "'");
            if (normalized.putIfAbsent(id, entry.getValue()) != null) {
                throw new IllegalArgumentException("duplicate source unit '" + id + "'");
            }
        }

        Map<String, String> hashes = new LinkedHashMap<>();
        Map<String, String> abiHashes = new LinkedHashMap<>();
        Map<String, Ast.Program> read = new LinkedHashMap<>();
        Map<String, ParsedUnit> stagedParsed = new LinkedHashMap<>();
        LinkedHashSet<String> reparsed = new LinkedHashSet<>();

        // Parse all *changed* inputs before resolving the complete graph.
        // This is in-memory only: AST keys include strict-vs-legacy parser
        // mode via separate maps. Never treat parse reuse as type validation.
        for (Map.Entry<String, String> entry : normalized.entrySet()) {
            String id = entry.getKey();
            String sourceDigest = digest(entry.getValue());
            hashes.put(id, sourceDigest);
            ParsedUnit previous = sameLayout ? selectedParsedCache.get(id) : null;
            ParsedUnit unit;
            if (previous != null && previous.sourceDigest().equals(sourceDigest)) {
                unit = previous;
            } else {
                final Ast.Program rawProgram;
                final Ast.Program expandedProgram;
                try {
                    rawProgram = layout.withEffectiveNamespace(id, staticAot
                            ? Parser.parseStrictAttoForStaticAot(entry.getValue()) : strictAtto
                            ? Parser.parseStrictAtto(entry.getValue())
                            : Parser.parseSourceUnit(entry.getValue(), id));
                    expandedProgram = AnnotationExpander.expand(rawProgram);
                } catch (IllegalArgumentException invalid) {
                    throw new SourceUnitDiagnosticException(id, "", "", invalid);
                }
                unit = new ParsedUnit(sourceDigest, rawProgram, expandedProgram);
                reparsed.add(id);
            }
            stagedParsed.put(id, unit);
            read.put(id, unit.program());
        }
        if (BuiltInPairs.usedInAny(read)) {
            stagedParsed.replaceAll((id, unit) -> BuiltInPairs.usedIn(unit.program()) ? unit
                    : new ParsedUnit(unit.sourceDigest(), BuiltInPairs.declaredIn(unit.rawProgram()),
                            BuiltInPairs.declaredIn(unit.program())));
            stagedParsed.forEach((id, unit) -> read.put(id, unit.program()));
        }

        // The cache keeps the constants; everything below sees their values.
        Map<String, Ast.Program> written = new LinkedHashMap<>();
        stagedParsed.forEach((id, unit) -> written.put(id, unit.rawProgram()));
        Map<String, String> foreignConstants = new LinkedHashMap<>();
        Map<String, Ast.Program> raw = FileConstants.expand(written, (unit, imported) -> {
            try {
                return ImportGraph.resolveImportUnitId(unit, imported, normalized.keySet(), normalizedImportResolutions);
            } catch (IllegalArgumentException unresolved) {
                if (imported.kind() == Ast.ImportKind.CONST) throw unresolved;
                return null; // the import checks below report it
            }
        }, foreignConstants);
        Map<String, Ast.Program> parsed = new LinkedHashMap<>();
        raw.forEach((id, program) -> parsed.put(id, program == written.get(id)
                ? read.get(id) : AnnotationExpander.expand(program)));

        // Revalidate the complete current package snapshot before any cache
        // reuse or per-file type checking. Metadata only: no executable slots.
        if (!layout.equals(PackageLayout.NONE)) {
            Map<String, Ast.Program> rawUnits = new LinkedHashMap<>();
            stagedParsed.forEach((id, unit) -> rawUnits.put(id, unit.rawProgram()));
            PackageReceiverPreflight.validate(layout, rawUnits);
        }

        if (strictAtto) {
            for (Map.Entry<String, Ast.Program> entry : parsed.entrySet()) {
                String unitId = entry.getKey();
                for (Ast.ImportDecl imported : entry.getValue().imports()) {
                    final String target;
                    try {
                        target = ImportGraph.resolveImportUnitId(
                                unitId, imported, parsed.keySet(), normalizedImportResolutions);
                    } catch (IllegalArgumentException invalid) {
                        throw new SourceUnitDiagnosticException(unitId, "", "", invalid);
                    }
                    if (target == null) {
                        throw new SourceUnitDiagnosticException(unitId, "", "",
                                new IllegalArgumentException(
                                        "ATTO_STRICT_IMPORT_GRAPH_UNVERIFIED: unresolved import '"
                                        + imported.path() + "' needs a supplied strict-profile source unit"));
                    }
                }
            }
        }
        ImportGraph.validateLinkedImports(parsed, normalizedImportResolutions);
        if (staticAot && parsed.values().stream().flatMap(program -> program.imports().stream())
                .anyMatch(imported -> ImportRules.isJavaPath(imported.path()))) {
            throw new IllegalArgumentException("ATTO_STATIC_SOURCE_GRAPH: Java host imports are unsupported");
        }
        // This is a fresh complete inventory, after annotation expansion.
        // Without inheritance every statically resolved concrete nominal slot
        // has an exact implementation. Do not reuse this proof in ordinary
        // incremental, hot-reload, or host-interoperable builds.
        boolean closedAotNominals = staticAot && parsed.values().stream().noneMatch(program ->
                program.modules().stream().flatMap(module -> module.declarations().stream())
                        .anyMatch(declaration -> declaration instanceof Ast.ClassDecl c && !c.parents().isEmpty()));
        Map<String, Set<String>> dependencies =
                ImportGraph.resolveDependencies(parsed, normalized.keySet(), normalizedImportResolutions);
        List<List<String>> initializationGroups = ImportGraph.initializationGroups(dependencies);

        // A dependency SET is not sufficient: swapping the binding of two
        // imports can retain exactly the same set of target source IDs.
        // Resolve every declaration again against this complete snapshot.
        Map<String, List<ImportBinding>> resolvedBindings = new LinkedHashMap<>();
        LinkedHashSet<String> unversioned = new LinkedHashSet<>();
        for (Map.Entry<String, Ast.Program> entry : parsed.entrySet()) {
            String id = entry.getKey();
            ArrayList<ImportBinding> targets = new ArrayList<>();
            for (Ast.ImportDecl imported : entry.getValue().imports()) {
                String target = ImportGraph.resolveImportUnitId(
                        id, imported, parsed.keySet(), normalizedImportResolutions);
                if (target == null) {
                    // Unknown host/package interface: never keep an unchecked
                    // cached type result across builds without version proof.
                    unversioned.add(id);
                    targets.add(new ImportBinding(imported, null));
                } else {
                    targets.add(new ImportBinding(imported, target));
                }
            }
            resolvedBindings.put(id, List.copyOf(targets));
        }

        // The same spelling can denote a different class after an import
        // changes. Resolve nominal identities before classifying read loans.
        Set<Ast.Param> readSlots = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Map<Ast.Param, Ast.Param> origins = new java.util.IdentityHashMap<>();
        Set<Ast.MethodDecl> writers = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Map<Ast.MethodDecl, Ast.MethodDecl> methodOrigins = new java.util.IdentityHashMap<>();
        Map<String, OwnershipChecker.MethodExports> exportsById = new LinkedHashMap<>();
        Map<String, Map<String, Ast.ModuleDecl>> modulesById = new LinkedHashMap<>();
        Map<String, LinkedClasses> linkedById = new LinkedHashMap<>();
        for (var entry : parsed.entrySet()) {
            String id = entry.getKey();
            var linked = linkedPublicClasses(id, entry.getValue(), parsed, normalizedImportResolutions,
                    origins, methodOrigins);
            linkedById.put(id, linked);
            Map<String, Ast.ModuleDecl> modules;
            Map<String, Ast.InterfaceDecl> interfaces;
            try {
                modules = linkedImportedModules(id, entry.getValue(), parsed, normalizedImportResolutions, origins);
                interfaces = linkedInterfaces(id, entry.getValue(), parsed, normalizedImportResolutions);
                modulesById.put(id, modules);
            } catch (IllegalArgumentException invalid) {
                modules = Map.of(); // the check below reports it with its source unit
                interfaces = Map.of();
            }
            exportsById.put(id, new OwnershipChecker.MethodExports(
                    entry.getValue(), linked.ownershipClasses(), modules, interfaces));
        }
        // A method may write its object through a class from another unit, in any import order.
        boolean settled;
        int known;
        do {
            known = writers.size();
            for (var exports : exportsById.values()) exports.addWriters(writers);
            methodOrigins.forEach((linked, original) -> {
                if (writers.contains(original)) writers.add(linked);
                else if (writers.contains(linked)) writers.add(original); // its override is in the importer
            });
        } while (writers.size() != known);
        // Likewise, a function may pass its array on to a reader in another unit.
        do {
            settled = true;
            for (var exports : exportsById.values()) {
                if (exports.addReads(readSlots)) settled = false;
            }
            origins.forEach((linked, original) -> {
                if (readSlots.contains(original)) readSlots.add(linked);
            });
        } while (!settled);
        exportsById.keySet().forEach(id -> {
            String abi = abiDigest(parsed.get(id), readSlots, writers);
            String constants = foreignConstants.get(id); // part of the code of this file
            abiHashes.put(id, constants == null ? abi : digest(abi + constants));
        });

        LinkedHashSet<String> dirty = new LinkedHashSet<>();
        LinkedHashSet<String> abiChanged = new LinkedHashSet<>();
        for (String id : normalized.keySet()) {
            CompiledUnit previous = sameLayout ? selectedCache.get(id) : null;
            boolean sourceChanged = previous == null || !previous.sourceDigest().equals(hashes.get(id));
            boolean depsChanged = previous == null || !previous.dependencies().equals(dependencies.get(id));
            boolean bindingsChanged = previous == null
                    || !resolvedBindings.get(id).equals(selectedBindingCache.get(id));
            if (sourceChanged || depsChanged || bindingsChanged || unversioned.contains(id)) {
                dirty.add(id);
            }
            if (previous == null || !previous.abiDigest().equals(abiHashes.get(id))
                    || bindingsChanged || unversioned.contains(id)) {
                // Binding changes may alter exposed identities even when the
                // raw public declaration text is unchanged.
                abiChanged.add(id);
                // An override in another file can change how this file's own calls check.
                dirty.add(id);
            }
        }

        /*
         * ABI changes invalidate the full reverse-import closure. This remains
         * conservative until the cross-unit linker tracks exactly which public
         * imported symbols are re-exported by each dependent. Crucially,
         * implementation-only source changes do not enter this queue.
         */
        Map<String, Set<String>> reverse = reverseDependencies(dependencies);
        ArrayDeque<String> abiQueue = new ArrayDeque<>(abiChanged);
        LinkedHashSet<String> abiAffected = new LinkedHashSet<>(abiChanged);
        while (!abiQueue.isEmpty()) {
            String changed = abiQueue.removeFirst();
            for (String dependent : reverse.getOrDefault(changed, Set.of())) {
                dirty.add(dependent);
                if (abiAffected.add(dependent)) abiQueue.addLast(dependent);
            }
        }

        LinkedHashMap<String, CompiledUnit> next = new LinkedHashMap<>();
        LinkedHashSet<String> rebuilt = new LinkedHashSet<>();
        LinkedHashSet<String> reused = new LinkedHashSet<>();

        for (String id : normalized.keySet()) {
            if (sameLayout && !dirty.contains(id) && selectedCache.containsKey(id)) {
                next.put(id, selectedCache.get(id));
                reused.add(id);
                continue;
            }

            Ast.Program checked;
            TypeChecker.BufferedStdioParkingProof stdioProof = null;
            TypeChecker.RequestEffectFacts requestEffects = null;
            var crossFile = new OwnershipChecker.CrossFileLoans();
            LinkedClasses linked = linkedById.get(id);
            Map<String, Ast.InterfaceDecl> contracts =
                    linkedInterfaces(id, parsed.get(id), parsed, normalizedImportResolutions);
            try {
                var linkedModules = linkedImportedModules(id, parsed.get(id), parsed,
                        normalizedImportResolutions);
                var linkedFunctions = linkedImportedFunctions(id, parsed.get(id), parsed,
                        normalizedImportResolutions, readSlots);
                TypeChecker.TypeCheckResult analysis =
                        TypeChecker.checkTypesWithLinkedMetadataWithDiagnostics(
                                withImportedEnums(raw.get(id), linkedModules,
                                        namedEnums(id, parsed.get(id), parsed, normalizedImportResolutions)),
                                linked.classes(), linked.aliases(), contracts, linkedModules,
                                linkedFunctions, strictAtto,
                                dev.oreslang.runtime.AttoCheckedI64Profile.select(normalized.get(id), id),
                                id.equals(bufferedStdioEntry), true, closedAotNominals, id);
                checked = analysis.program();
                requestEffects = analysis.requestEffects();
                var exportedModes = OwnershipChecker.exportedMethodModes(parsed.get(id), readSlots);
                var ownWriters = OwnershipChecker.writerKeys(parsed.get(id), writers);
                // The same parameter objects as in readSlots.
                var linkedOwnershipModules = modulesById.getOrDefault(id, linkedModules);
                if (analysis.typedStdioSites() != null) {
                    if (dependencies.values().stream().anyMatch(deps -> deps.contains(id)))
                        throw new IllegalArgumentException(
                                "STDOUT_RUNTIME_PARK_LOWERING_UNVERIFIED: another unit imports the suspended stdio entry");
                    stdioProof = OwnershipChecker.checkLinkedBufferedStdio(analysis,
                            linked.ownershipClasses(), linkedOwnershipModules, linkedFunctions,
                            contracts, readSlots, writers, ownWriters, exportedModes);
                } else {
                    OwnershipChecker.checkWithImportedClasses(
                            checked, linked.ownershipClasses(), analysis.shortInferredAliases(),
                            linkedOwnershipModules, linkedFunctions,
                            contracts, readSlots, writers, ownWriters, exportedModes, crossFile);
                }
            } catch (IllegalArgumentException invalid) {
                Ast.Program sourceProgram = parsed.get(id);
                String moduleName = sourceProgram.modules().size() == 1
                        ? sourceProgram.modules().get(0).name() : "";
                throw new SourceUnitDiagnosticException(
                        id, moduleName, sourceProgram.namespace(), invalid);
            }
            CompiledUnit unit = new CompiledUnit(
                    id,
                    layout.packageId(id),
                    checked.namespace(),
                    hashes.get(id),
                    abiHashes.get(id),
                    dependencies.get(id),
                    normalized.get(id),
                    checked,
                    stdioProof,
                    requestEffects,
                    crossFile.calls(),
                    crossFile.parking());
            next.put(id, unit);
            rebuilt.add(id);
        }

        SourceRequestEffectVerifier.verify(next, normalizedImportResolutions);

        // Publish syntax, imported bindings and checked units together ONLY
        // after all graph validation, type/ownership checks have succeeded.
        CacheObservation published = prepareObservation(strictAtto, next);
        BuildResult result = new BuildResult(
                Map.copyOf(next), Set.copyOf(rebuilt), Set.copyOf(reused),
                initializationGroups, Set.copyOf(reparsed));
        selectedCache.clear();
        selectedCache.putAll(next);
        selectedParsedCache.clear();
        selectedParsedCache.putAll(stagedParsed);
        selectedBindingCache.clear();
        selectedBindingCache.putAll(resolvedBindings);
        if (strictAtto) strictLayout = layout; else legacyLayout = layout;
        observation = published;
        return result;
    }

    /**
     * A file whose members all live in `define module ...` has no source file
     * root; using Error(...) there still makes the parser add its prelude class
     * to one. That synthetic root must not shadow the file's real modules.
     */
    private static boolean onlyPrelude(Ast.ModuleDecl root) {
        return root.declarations().stream().allMatch(declaration ->
                declaration instanceof Ast.ClassDecl klass
                        && klass.annotations().stream()
                                .anyMatch(annotation -> annotation.name().equals("$Prelude")));
    }

    /** Imported source modules by local alias, from their resolved units. */
    private static Map<String, Ast.ModuleDecl> linkedImportedModules(
            String id, Ast.Program program, Map<String, Ast.Program> parsed,
            Map<String, Map<String, String>> importResolutions) {
        return linkedImportedModules(id, program, parsed, importResolutions, new java.util.IdentityHashMap<>());
    }

    private static Ast.ModuleDecl withDeclarations(Ast.ModuleDecl module, List<Ast.Decl> declarations) {
        return new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(),
                declarations, module.visibility());
    }

    /**
     * The public enums of the imported files, as declarations of this one under the
     * names that it uses. So {@code lib.Poll.Ready} is found like a variant of its own.
     */
    private static Ast.Program withImportedEnums(
            Ast.Program program, Map<String, Ast.ModuleDecl> linkedModules, List<Ast.EnumDecl> named) {
        List<Ast.Decl> imported = new ArrayList<>(named);
        for (Ast.ModuleDecl module : linkedModules.values()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.EnumDecl enumeration && enumeration.origin() != null
                        && enumeration.visibility() == Ast.Visibility.PUBLIC) imported.add(enumeration);
            }
        }
        if (imported.isEmpty()) return program;
        List<Ast.ModuleDecl> modules = new ArrayList<>(program.modules());
        int root = 0;
        while (root < modules.size() && !modules.get(root).name().equals(Parser.ROOT_MODULE)) root++;
        if (root == modules.size()) {
            modules.add(new Ast.ModuleDecl(Parser.ROOT_MODULE, List.of(), List.of(), imported, Ast.Visibility.PRIVATE));
        } else {
            List<Ast.Decl> declarations = new ArrayList<>(modules.get(root).declarations());
            declarations.addAll(imported);
            modules.set(root, withDeclarations(modules.get(root), declarations));
        }
        return new Ast.Program(program.namespace(), program.imports(), modules, program.exports());
    }

    /** The enums that {@code import enum} selects, under the names that this file gives them. */
    private static List<Ast.EnumDecl> namedEnums(
            String id, Ast.Program program, Map<String, Ast.Program> parsed,
            Map<String, Map<String, String>> importResolutions) {
        List<Ast.EnumDecl> result = new ArrayList<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.kind() != Ast.ImportKind.ENUM || imported.wildcard()) continue;
            String targetId = ImportGraph.resolveImportUnitId(id, imported, parsed.keySet(), importResolutions);
            Ast.Program target = targetId == null ? null : parsed.get(targetId);
            if (target == null) continue;
            Map<String, String> local = typeNames(id, program, targetId, parsed.keySet(), importResolutions);
            for (String name : imported.names()) {
                Ast.EnumDecl enumeration = (Ast.EnumDecl) rootDeclaration(target, name);
                requireImportedTypes(imported, target, enumeration, local);
                Ast.EnumDecl renamed = (Ast.EnumDecl) ForeignModuleQualifier.withNames(enumeration, local);
                result.add(renamed.importedAs(ImportRules.localName(imported, name), new Ast.EnumOrigin(targetId, name)));
            }
        }
        return result;
    }

    /** What the importer calls the types that it imports by name from {@code targetId}. */
    private static Map<String, String> typeNames(
            String id, Ast.Program program, String targetId, Set<String> units,
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (Ast.ImportDecl each : program.imports()) {
            if (each.wildcard() || ImportRules.isReexport(each) || !ImportRules.isTypeOnlyKind(each.kind())
                    || ImportRules.isJavaPath(each.path())
                    || !targetId.equals(ImportGraph.resolveImportUnitId(id, each, units, importResolutions))) continue;
            for (String name : each.names()) result.put(name, ImportRules.localName(each, name));
        }
        return result;
    }

    /** The namespaces of a file by what they stand for. */
    private static Map<String, String> namespaces(
            String id, Ast.Program program, Set<String> units, Map<String, Map<String, String>> importResolutions) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Ast.ImportDecl each : program.imports()) {
            if (ImportRules.isReexport(each) || ImportRules.isJavaPath(each.path())
                    || each.kind() != Ast.ImportKind.MODULE && !each.wildcard()) continue;
            String unit = ImportGraph.resolveImportUnitId(id, each, units, importResolutions);
            if (unit == null) continue;
            if (each.wildcard()) result.putIfAbsent(unit, each.namespace());
            else for (String name : each.names()) result.putIfAbsent(unit + '\0' + name, ImportRules.localName(each, name));
        }
        return result;
    }

    /**
     * What another file calls its types and this file calls otherwise: enums imported with
     * {@code as}, types of a namespace that both import, and the built-in pair.
     */
    private static Map<String, String> otherNames(
            String id, Ast.Program program, String ownerId, Ast.Program owner, Set<String> units,
            Map<String, Map<String, String>> importResolutions) {
        Map<String, String> names = typeNames(id, program, ownerId, units, importResolutions);
        names.entrySet().removeIf(each -> each.getKey().equals(each.getValue())
                || !(rootDeclaration(owner, each.getKey()) instanceof Ast.EnumDecl));
        String pair = BuiltInPairs.renamed(program, owner);
        if (pair != null) names.put(Parser.PAIR, pair);
        Map<String, String> here = namespaces(id, program, units, importResolutions);
        namespaces(ownerId, owner, units, importResolutions).forEach((unit, alias) -> {
            String local = here.get(unit);
            if (local != null && !local.equals(alias)) names.put(alias + ".", local + ".");
        });
        return names;
    }

    private static Ast.Decl rootDeclaration(Ast.Program program, String name) {
        for (Ast.ModuleDecl module : program.modules()) {
            if (!module.name().equals(Parser.ROOT_MODULE)) continue;
            for (Ast.Decl declaration : module.declarations()) {
                if (name.equals(declaredType(declaration))) return declaration;
            }
        }
        return null;
    }

    private static String declaredType(Ast.Decl declaration) {
        return switch (declaration) {
            case Ast.EnumDecl each -> each.name();
            case Ast.ClassDecl each -> each.name();
            case Ast.InterfaceDecl each -> each.name();
            default -> null;
        };
    }

    /**
     * What a variant holds keeps its type name. Here that name could mean another
     * type, so the file has to import such a type too.
     */
    private static void requireImportedTypes(
            Ast.ImportDecl imported, Ast.Program target, Ast.EnumDecl enumeration, Map<String, String> local) {
        for (Ast.ModuleDecl module : target.modules()) {
            if (!module.name().equals(Parser.ROOT_MODULE)) continue;
            Ast.ModuleDecl alone = withDeclarations(module, List.of(enumeration));
            for (Ast.Decl declaration : module.declarations()) {
                String type = declaredType(declaration);
                if (type == null || local.containsKey(type) || BuiltInPairs.is(declaration)
                        || !ForeignModuleQualifier.mentions(alone, Set.of(type))) continue;
                throw new IllegalArgumentException("enum '" + enumeration.name() + "' of '" + imported.path()
                        + "' holds a '" + type + "'; import that type from there too");
            }
        }
    }

    /** {@code Color} for an enum {@code paint.Color} of a module. */
    private static String simpleName(Ast.EnumDecl enumeration) {
        return enumeration.name().substring(enumeration.name().lastIndexOf('.') + 1);
    }

    /** Qualifies a module under its alias, and records which parameter each function parameter came from. */
    private static Ast.ModuleDecl qualifyLinkedModule(
            String alias, String unitId, Ast.ModuleDecl module, Map<Ast.Param, Ast.Param> origins,
            Map<String, String> names) {
        Ast.ModuleDecl qualified = ForeignModuleQualifier.qualify(alias, module, names);
        qualified = withDeclarations(qualified, qualified.declarations().stream()
                .map(each -> each instanceof Ast.EnumDecl enumeration
                        ? enumeration.importedAs(alias + "." + simpleName(enumeration),
                                new Ast.EnumOrigin(unitId, enumeration.name())) : each).toList());
        for (int i = 0; i < module.declarations().size(); i++) {
            if (!(module.declarations().get(i) instanceof Ast.FunctionDecl original)) continue;
            var linked = (Ast.FunctionDecl) qualified.declarations().get(i);
            for (int j = 0; j < original.parameters().size(); j++) {
                origins.put(linked.parameters().get(j), original.parameters().get(j));
            }
        }
        return qualified;
    }

    private static Map<String, Ast.ModuleDecl> linkedImportedModules(
            String id, Ast.Program program, Map<String, Ast.Program> parsed,
            Map<String, Map<String, String>> importResolutions, Map<Ast.Param, Ast.Param> origins) {
        LinkedHashMap<String, Ast.ModuleDecl> result = new LinkedHashMap<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.wildcard() && imported.namespace() != null
                    && !ImportRules.isJavaPath(imported.path())) {
                // `import * as alias from "./file.atto"`: the target's
                // file-root public declarations, linked under the alias.
                String targetId = ImportGraph.resolveImportUnitId(
                        id, imported, parsed.keySet(), importResolutions);
                Ast.Program target = targetId == null ? null : parsed.get(targetId);
                if (target == null) continue;
                java.util.Set<String> privateModules = new java.util.HashSet<>();
                for (Ast.ModuleDecl module : target.modules()) {
                    if (!module.name().equals(Parser.ROOT_MODULE)
                            && module.visibility() != Ast.Visibility.PUBLIC) privateModules.add(module.name());
                }
                String leaked = ImportedMemberScan.firstReference(program, imported.namespace(), privateModules);
                if (leaked != null) {
                    throw new IllegalArgumentException("module '" + leaked + "' in '" + imported.path()
                            + "' is private and is not exported through 'import * as "
                            + imported.namespace() + "'");
                }
                java.util.Set<String> privateEnums = new java.util.HashSet<>();
                for (Ast.ModuleDecl module : target.modules()) {
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.EnumDecl enumeration
                                && enumeration.visibility() != Ast.Visibility.PUBLIC) privateEnums.add(enumeration.name());
                    }
                }
                String hidden = ImportedMemberScan.firstReference(program, imported.namespace(), privateEnums);
                if (hidden != null) {
                    throw new IllegalArgumentException("enum '" + hidden + "' in '" + imported.path()
                            + "' is private; declare it with pub to use it as " + imported.namespace() + "." + hidden);
                }
                for (Ast.ModuleDecl module : Reexports.publicRoot(targetId, parsed, importResolutions)) {
                    if (onlyPrelude(module)) continue;
                    Ast.ModuleDecl qualified = qualifyLinkedModule(imported.namespace(), targetId, module, origins,
                            otherNames(id, program, targetId, target, parsed.keySet(), importResolutions));
                    if (result.putIfAbsent(imported.namespace(), new Ast.ModuleDecl(imported.namespace(),
                            qualified.annotations(), qualified.contracts(), qualified.declarations(),
                            Ast.Visibility.PUBLIC)) != null) {
                        throw new IllegalArgumentException(
                                "duplicate imported module binding '" + imported.namespace() + "'");
                    }
                }
                continue;
            }
            if (imported.kind() != Ast.ImportKind.MODULE || imported.wildcard()) continue;
            // Same resolution as class linking: explicit resolver entries
            // first, then supplied relative units (ImportGraph proves identity).
            String targetId = ImportGraph.resolveImportUnitId(
                    id, imported, parsed.keySet(), importResolutions);
            Ast.Program target = targetId == null ? null : parsed.get(targetId);
            if (target == null) continue;
            for (String name : imported.names()) {
                for (Ast.ModuleDecl module : target.modules()) {
                    if (module.name().equals(name)) {
                        String alias = dev.oreslang.imports.ImportRules.localName(imported, name);
                        String hidden = ImportedMemberScan.firstReference(
                                program, alias, ImportedMemberScan.privateEnums(module));
                        if (hidden != null) {
                            throw new IllegalArgumentException("module '" + name + "' does not export '" + hidden
                                    + "'; it is private to that module");
                        }
                        if (result.putIfAbsent(alias, qualifyLinkedModule(alias, targetId, module, origins,
                                otherNames(id, program, targetId, target, parsed.keySet(), importResolutions))) != null) {
                            throw new IllegalArgumentException(
                                    "duplicate imported module binding '" + alias + "'");
                        }
                    }
                }
            }
        }
        return result;
    }

    /** Declarations behind explicit `import fnc f from ...` bindings, by local name. */
    private static Map<String, Ast.FunctionDecl> linkedImportedFunctions(
            String id, Ast.Program program, Map<String, Ast.Program> parsed,
            Map<String, Map<String, String>> importResolutions, Set<Ast.Param> readSlots) {
        LinkedHashMap<String, Ast.FunctionDecl> result = new LinkedHashMap<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.kind() == Ast.ImportKind.ENUM && !imported.wildcard()) {
                // The methods of an enum are functions `Status$label(Status self, ...)` of its file.
                String home = ImportGraph.resolveImportUnitId(id, imported, parsed.keySet(), importResolutions);
                Ast.Program source = home == null ? null : parsed.get(home);
                if (source == null) continue;
                var names = otherNames(id, program, home, source, parsed.keySet(), importResolutions);
                for (Ast.ModuleDecl module : source.modules()) {
                    if (!module.name().equals(Parser.ROOT_MODULE)) continue;
                    for (Ast.Decl declaration : module.declarations()) {
                        if (!(declaration instanceof Ast.FunctionDecl method)) continue;
                        for (String name : imported.names()) {
                            if (method.name().startsWith(name + "$")) {
                                result.put(ImportRules.localName(imported, name) + method.name().substring(name.length()),
                                        linkedByName(method, names, readSlots));
                            }
                        }
                    }
                }
                continue;
            }
            if (imported.kind() != Ast.ImportKind.FUNCTION || imported.wildcard()) continue;
            String targetId = ImportGraph.resolveImportUnitId(
                    id, imported, parsed.keySet(), importResolutions);
            Ast.Program target = targetId == null ? null : parsed.get(targetId);
            if (target == null) continue;
            for (String name : imported.names()) {
                Ast.FunctionDecl match = null;
                int matches = 0;
                Ast.Program owner = target;
                String ownerId = targetId;
                for (Ast.ModuleDecl module : target.modules()) {
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.FunctionDecl fn
                                && fn.visibility() == Ast.Visibility.PUBLIC
                                && fn.name().equals(name)) {
                            match = fn;
                            matches++;
                        }
                    }
                }
                if (matches == 0 && Reexports.find(targetId, Ast.ImportKind.FUNCTION, name, parsed,
                        importResolutions) instanceof Reexports.Origin origin
                        && origin.declaration() instanceof Ast.FunctionDecl fn) {
                    match = fn;
                    matches = 1;
                    owner = parsed.get(origin.unitId());
                    ownerId = origin.unitId();
                }
                // Overloads stay opaque; ImportGraph already rejects ambiguity.
                if (matches == 1) {
                    result.putIfAbsent(ImportRules.localName(imported, name), linkedByName(match,
                            otherNames(id, program, ownerId, owner, parsed.keySet(), importResolutions), readSlots));
                }
            }
        }
        return result;
    }

    /** A function of another file with the names that this file has for its types. */
    private static Ast.FunctionDecl linkedByName(
            Ast.FunctionDecl function, Map<String, String> names, Set<Ast.Param> readSlots) {
        var linked = (Ast.FunctionDecl) ForeignModuleQualifier.withNames(function, names);
        for (int i = 0; i < function.parameters().size(); i++) {
            if (readSlots.contains(function.parameters().get(i))) readSlots.add(linked.parameters().get(i));
        }
        return linked;
    }

    private record LinkedClasses(
            Map<String, Ast.ClassDecl> classes,
            Map<String, Map<String, Ast.TypeAliasDecl>> aliases,
            Map<String, Ast.ClassDecl> ownershipClasses) { }

    private static Ast.ClassDecl qualifyLinkedClass(String alias, Ast.ModuleDecl module,
            Ast.ClassDecl original, Map<Ast.Param, Ast.Param> origins,
            Map<Ast.MethodDecl, Ast.MethodDecl> methodOrigins, Map<String, String> names) {
        // Qualifying sibling types may rebuild method parameters. Map each
        // slot by declaration identity and index, never by short type name.
        return keepOrigins(original, ForeignModuleQualifier.qualify(alias, module, original, names), origins, methodOrigins);
    }

    private static Ast.ClassDecl keepOrigins(Ast.ClassDecl original, Ast.ClassDecl linked,
            Map<Ast.Param, Ast.Param> origins, Map<Ast.MethodDecl, Ast.MethodDecl> methodOrigins) {
        if (linked != original) {
            for (int i = 0; i < original.methods().size(); i++) {
                var method = original.methods().get(i);
                var rewritten = linked.methods().get(i);
                methodOrigins.put(rewritten, method);
                for (int j = 0; j < method.parameters().size(); j++) {
                    origins.put(rewritten.parameters().get(j), method.parameters().get(j));
                }
            }
        }
        return linked;
    }

    private static LinkedClasses linkedPublicClasses(
            String unitId,
            Ast.Program importer,
            Map<String, Ast.Program> parsed,
            Map<String, Map<String, String>> importResolutions, Map<Ast.Param, Ast.Param> origins,
            Map<Ast.MethodDecl, Ast.MethodDecl> methodOrigins) {
        LinkedHashMap<String, Ast.ClassDecl> linked = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, Ast.TypeAliasDecl>> aliases = new LinkedHashMap<>();
        LinkedHashMap<String, Ast.ClassDecl> ownershipClasses = new LinkedHashMap<>();
        for (Ast.ImportDecl imported : importer.imports()) {
            // Both classes and actors have nominal method/protocol metadata.
            // ImportGraph already proves the requested public declaration kind;
            // dropping ACTOR here previously let Worker.receive() fall through
            // to the unknown-member path without checking mailbox ingress.
            if (imported.wildcard() && imported.namespace() != null
                    && !ImportRules.isJavaPath(imported.path())) {
                String sourceId = ImportGraph.resolveImportUnitId(
                        unitId, imported, parsed.keySet(), importResolutions);
                Ast.Program source = sourceId == null ? null : parsed.get(sourceId);
                if (source == null) continue;
                for (Ast.ModuleDecl module : Reexports.publicRoot(sourceId, parsed, importResolutions)) {
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.ClassDecl klass
                                && klass.visibility() == Ast.Visibility.PUBLIC
                                && klass.actorKind() == Ast.ActorKind.NONE) {
                            String qualified = imported.namespace() + "." + klass.name();
                            Ast.ClassDecl linkedClass =
                                    qualifyLinkedClass(imported.namespace(), module, klass, origins, methodOrigins,
                                            otherNames(unitId, importer, sourceId, source, parsed.keySet(),
                                                    importResolutions));
                            if (ownershipClasses.putIfAbsent(qualified, linkedClass) != null
                                    || linked.putIfAbsent(qualified, linkedClass) != null) {
                                throw new IllegalArgumentException(
                                        "ambiguous linked namespace class '" + qualified + "'");
                            }
                            aliases.put(qualified, Map.of());
                        }
                    }
                }
                continue;
            }
            if (ImportRules.isReexport(imported)) continue; // adds nothing to this file's scope
            if (imported.wildcard() || (!imported.kind().isClass()
                    && imported.kind() != Ast.ImportKind.ACTOR
                    && imported.kind() != Ast.ImportKind.MODULE)) continue;
            String sourceId = ImportGraph.resolveImportUnitId(
                    unitId, imported, parsed.keySet(), importResolutions);
            if (sourceId == null) continue; // external resolution remains opaque
            Ast.Program source = parsed.get(sourceId);
            if (source == null) {
                throw new IllegalArgumentException("missing linked class source '" + sourceId + "'");
            }
            if (imported.kind() == Ast.ImportKind.MODULE) {
                // The validated import graph establishes source-unit identity.
                // Link public ordinary classes and actor declarations under the
                // exact explicit module qualifier; no short-name export.
                for (String moduleName : imported.names()) {
                    Ast.ModuleDecl selected = null;
                    for (Ast.ModuleDecl module : source.modules()) {
                        if (!module.name().equals(moduleName)
                                || module.visibility() != Ast.Visibility.PUBLIC) continue;
                        if (selected != null) {
                            throw new IllegalArgumentException(
                                    "ambiguous linked module '" + moduleName + "'");
                        }
                        selected = module;
                    }
                    if (selected == null) {
                        throw new IllegalArgumentException(
                                "missing linked module '" + moduleName + "'");
                    }
                    String moduleAlias = ImportRules.localName(imported, moduleName);
                    String prefix = moduleAlias + ".";
                    LinkedHashMap<String, Ast.TypeAliasDecl> moduleAliases = new LinkedHashMap<>();
                    for (Ast.Decl companion : selected.declarations()) {
                        if (companion instanceof Ast.TypeAliasDecl typeAlias
                                && moduleAliases.putIfAbsent(typeAlias.name(), typeAlias) != null) {
                            throw new IllegalArgumentException(
                                    "duplicate type alias in linked module: " + typeAlias.name());
                        }
                    }
                    for (Ast.Decl declaration : selected.declarations()) {
                        if (declaration instanceof Ast.ClassDecl klass
                                && klass.visibility() == Ast.Visibility.PUBLIC) {
                            String qualified = prefix + klass.name();
                            // Signatures name sibling module classes by short
                            // name; the importer only reaches them as alias.X.
                            Ast.ClassDecl linkedClass =
                                    qualifyLinkedClass(moduleAlias, selected, klass, origins, methodOrigins,
                                            otherNames(unitId, importer, sourceId, source, parsed.keySet(),
                                                    importResolutions));
                            if (ownershipClasses.putIfAbsent(qualified, linkedClass) != null
                                    || linked.putIfAbsent(qualified, linkedClass) != null) {
                                throw new IllegalArgumentException(
                                        "ambiguous linked public module class '" + qualified + "'");
                            }
                            aliases.put(qualified, Map.copyOf(moduleAliases));
                        }
                    }
                }
                continue;
            }
            for (String name : imported.names()) {
                Ast.ClassDecl resolved = null;
                Map<String, Ast.TypeAliasDecl> classAliases = Map.of();
                Reexports.Origin origin = ImportGraph.exportedMatches(source, imported.kind(), name) > 0 ? null
                        : Reexports.find(sourceId, imported.kind(), name, parsed, importResolutions);
                for (Ast.ModuleDecl module : origin == null ? source.modules() : List.of(origin.module())) {
                    // Visibility of an inner class is not a substitute for
                    // visibility of its owning module.
                    if (!module.name().equals(Parser.ROOT_MODULE)
                            && module.visibility() != Ast.Visibility.PUBLIC) continue;
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.ClassDecl klass
                                && klass.name().equals(name)
                                && klass.visibility() == Ast.Visibility.PUBLIC) {
                            if (resolved != null) {
                                throw new IllegalArgumentException(
                                        "ambiguous linked public class '" + name + "'");
                            }
                            resolved = dev.oreslang.ast.SealedActorState.lower(klass,
                                    dev.oreslang.ast.SealedActorState.classNames(source));
                            LinkedHashMap<String, Ast.TypeAliasDecl> moduleAliases = new LinkedHashMap<>();
                            for (Ast.Decl companion : module.declarations()) {
                                if (companion instanceof Ast.TypeAliasDecl alias
                                        && moduleAliases.putIfAbsent(alias.name(), alias) != null) {
                                    throw new IllegalArgumentException(
                                            "duplicate type alias in linked class module: " + alias.name());
                                }
                            }
                            classAliases = Map.copyOf(moduleAliases);
                        }
                    }
                }
                if (resolved != null) {
                    resolved = keepOrigins(resolved, (Ast.ClassDecl) ForeignModuleQualifier.withNames(
                            resolved, otherNames(unitId, importer, origin == null ? sourceId : origin.unitId(),
                                    origin == null ? source : parsed.get(origin.unitId()), parsed.keySet(),
                                    importResolutions)), origins, methodOrigins);
                }
                if (resolved == null || linked.putIfAbsent(name, resolved) != null) {
                    throw new IllegalArgumentException(
                            "missing or duplicate public linked class '" + name
                                    + "' in source unit '" + unitId + "'");
                }
                aliases.put(name, classAliases);
                if (ownershipClasses.putIfAbsent(name, resolved) != null) {
                    throw new IllegalArgumentException(
                            "ambiguous linked ownership class '" + name + "'");
                }
            }
        }
        return new LinkedClasses(
                Map.copyOf(linked), Map.copyOf(aliases), Map.copyOf(ownershipClasses));
    }

    public synchronized void clear() {
        CacheObservation published = new CacheObservation(
                Math.incrementExact(observation.revision()), Map.of(), Map.of());
        cache.clear();
        strictAttoCache.clear();
        parsedCache.clear();
        strictAttoParsedCache.clear();
        importBindingCache.clear();
        strictAttoImportBindingCache.clear();
        legacyLayout = PackageLayout.NONE;
        strictLayout = PackageLayout.NONE;
        observation = published;
    }

    /** Contracts, interfaces and traits that a unit imports by name, keyed by local name. */
    private static Map<String, Ast.InterfaceDecl> linkedInterfaces(
            String unitId,
            Ast.Program program,
            Map<String, Ast.Program> programs,
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, Ast.InterfaceDecl> result = new LinkedHashMap<>(
                linkedImportedContracts(unitId, program, programs, importResolutions));
        linkedImportedTraits(unitId, program, programs, importResolutions).forEach((name, trait) -> {
            Ast.InterfaceDecl previous = result.putIfAbsent(name, trait);
            if (previous != null && previous != trait) {
                throw new IllegalArgumentException(
                        "ambiguous imported contract/trait nominal name '" + name + "'");
            }
        });
        return result;
    }

    /**
     * Resolves named cross-file contract imports into type-only linker metadata.
     *
     * This deliberately does not splice foreign declarations into the local AST.
     * The first linked slice supports direct exported contracts. Inherited
     * cross-file contracts fail closed until parent-type provenance/substitution
     * is represented explicitly by the linker rather than guessed by name.
     */
    private static Map<String, Ast.InterfaceDecl> linkedImportedContracts(
            String unitId,
            Ast.Program program,
            Map<String, Ast.Program> programs,
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, Ast.InterfaceDecl> result = new LinkedHashMap<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.kind() != Ast.ImportKind.CONTRACT) continue;
            if (imported.wildcard()) {
                // Namespace-qualified contract references need a first-class
                // qualified nominal metadata model; do not manufacture one by
                // string concatenation.
                continue;
            }

            String targetId = ImportGraph.resolveImportUnitId(
                    unitId, imported, programs.keySet(), importResolutions);
            if (targetId == null) continue; // external/package resolver owns it
            Ast.Program target = programs.get(targetId);

            for (String sourceName : imported.names()) {
                Ast.InterfaceDecl match = null;
                for (Ast.ModuleDecl module : target.modules()) {
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.InterfaceDecl iface
                                && iface.moduleContract()
                                && iface.visibility() == Ast.Visibility.PUBLIC
                                && iface.name().equals(sourceName)) {
                            if (match != null) {
                                throw new IllegalArgumentException(
                                        "import contract '" + sourceName + "' from '" + imported.path()
                                                + "' is ambiguous in '" + targetId + "'");
                            }
                            match = iface;
                        }
                    }
                }
                if (match == null) {
                    // ImportGraph.validateLinkedImports should already diagnose
                    // this, but keep this boundary independently fail-closed.
                    throw new IllegalArgumentException(
                            "import contract '" + sourceName + "' from '" + imported.path()
                                    + "' does not resolve to an exported module contract");
                }
                if (!match.parents().isEmpty()) {
                    throw new IllegalArgumentException(
                            "imported module contract '" + sourceName
                                    + "' extends another contract; cross-file inherited contract metadata "
                                    + "is not yet linkable without explicit parent provenance");
                }
                validatePortableImportedContract(match, targetId);

                String localName = ImportRules.localName(imported, sourceName);
                Ast.InterfaceDecl previous = result.putIfAbsent(localName, match);
                if (previous != null && previous != match) {
                    throw new IllegalArgumentException(
                            "duplicate imported contract metadata for local name '" + localName + "'");
                }
            }
        }
        return Map.copyOf(result);
    }


    /**
     * Imports are checked first by ImportGraph. This step carries their
     * public nominal declarations into the type checker, including same-unit
     * ancestor traits needed for inherited generic method obligations.
     *
     * Never synthesize a trait from a structural shape, an ambient filesystem
     * path or a private/module-contract declaration. An ancestor's name is
     * type-checker metadata, not a new runtime export.
     */
    private static Map<String, Ast.InterfaceDecl> linkedImportedTraits(
            String unitId, Ast.Program program, Map<String, Ast.Program> programs,
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, Ast.InterfaceDecl> linked = new LinkedHashMap<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.kind() != Ast.ImportKind.TRAIT
                    && imported.kind() != Ast.ImportKind.INTERFACE) continue;
            if (imported.wildcard()) continue; // no unchecked wildcard name grants
            String targetId = ImportGraph.resolveImportUnitId(
                    unitId, imported, programs.keySet(), importResolutions);
            if (targetId == null) continue;
            Ast.Program target = programs.get(targetId);
            if (target == null) {
                throw new IllegalArgumentException(
                        "missing imported trait source unit '" + targetId + "'");
            }
            for (String sourceName : imported.names()) {
                collectImportedTraitAndAncestors(target, targetId, sourceName,
                        ImportRules.localName(imported, sourceName),
                        imported.kind(), linked, new LinkedHashSet<>(), 0);
            }
        }
        return Map.copyOf(linked);
    }

    private static void collectImportedTraitAndAncestors(
            Ast.Program target, String targetId, String sourceName,
            String localName, Ast.ImportKind expectedKind,
            Map<String, Ast.InterfaceDecl> linked,
            Set<String> visiting, int depth) {
        if (depth > 32 || !visiting.add(sourceName)) {
            throw new IllegalArgumentException(
                    "imported trait inheritance cycle/depth limit: " + sourceName);
        }
        try {
            Ast.InterfaceDecl match = null;
            for (Ast.ModuleDecl module : target.modules()) {
                for (Ast.Decl declaration : module.declarations()) {
                    if (declaration instanceof Ast.InterfaceDecl iface
                            && !iface.moduleContract()
                            && iface.visibility() == Ast.Visibility.PUBLIC
                            && iface.name().equals(sourceName)) {
                        if (match != null) {
                            throw new IllegalArgumentException(
                                    "ambiguous imported trait '" + sourceName
                                            + "' in '" + targetId + "'");
                        }
                        match = iface;
                    }
                }
            }
            if (match == null) {
                throw new IllegalArgumentException(
                        "imported trait '" + sourceName
                                + "' has no public non-contract declaration in '" + targetId + "'");
            }
            if ((expectedKind == Ast.ImportKind.TRAIT
                            && match.declarationKind() != Ast.InterfaceKind.TRAIT)
                    || (expectedKind == Ast.ImportKind.INTERFACE
                            && match.declarationKind() != Ast.InterfaceKind.INTERFACE)) {
                throw new IllegalArgumentException(
                        "import " + expectedKind.name().toLowerCase()
                                + " '" + sourceName + "' resolved to a mismatched declaration kind in '"
                                + targetId + "'");
            }
            Ast.InterfaceDecl existing = linked.putIfAbsent(localName, match);
            if (existing != null && existing != match) {
                throw new IllegalArgumentException(
                        "conflicting imported trait nominal '" + localName + "'");
            }
            for (Ast.TypeRef parent : match.parents()) {
                // A declared parent must be resolved from the SAME authenticated
                // imported source unit. Never look it up by arbitrary path.
                collectImportedTraitAndAncestors(target, targetId, parent.name(),
                        parent.name(), null, linked, visiting, depth + 1);
            }
        } finally {
            visiting.remove(sourceName);
        }
    }

    private static final Set<String> LINKABLE_CONTRACT_TYPES = Set.of(
            "int", "uint", "float", "decimal", "complex", "bool", "String", "void",
            "Object", "List", "Map", "Tuple", "FixedArray", "Option", "Result", "Future",
            "Iterator", "AsyncIterator", "IteratorResult", "Generator", "AsyncGenerator",
            "Channel", "SelectCase", "SelectSet", "SelectResult", "Fnc", "Sendable");

    private static void validatePortableImportedContract(
            Ast.InterfaceDecl contract,
            String targetId) {
        Set<String> contractGenerics = Set.copyOf(contract.genericParameters());
        for (Ast.InterfaceMember member : contract.members()) {
            if (member instanceof Ast.InterfaceFieldDecl field) {
                validatePortableContractType(
                        field.type(), contractGenerics, targetId, contract.name() + "." + field.name());
            } else if (member instanceof Ast.InterfaceFunctionDecl fn) {
                LinkedHashSet<String> generics = new LinkedHashSet<>(contractGenerics);
                generics.addAll(fn.genericParameters());
                for (Ast.Param param : fn.parameters()) {
                    validatePortableContractType(
                            param.type(), generics, targetId, contract.name() + "." + fn.name());
                }
                validatePortableContractType(
                        fn.returnType(), generics, targetId, contract.name() + "." + fn.name());
            } else if (member instanceof Ast.InterfaceActorMethodDecl method) {
                for (Ast.Param param : method.parameters()) {
                    validatePortableContractType(param.type(), contractGenerics, targetId,
                            contract.name() + "." + method.actorName() + "." + method.name());
                }
                validatePortableContractType(method.returnType(), contractGenerics, targetId,
                        contract.name() + "." + method.actorName() + "." + method.name());
            }
        }
    }

    private static void validatePortableContractType(
            Ast.TypeRef ref,
            Set<String> generics,
            String targetId,
            String member) {
        if (ref == null) {
            throw new IllegalArgumentException(
                    "imported module contract member '" + member + "' from '" + targetId
                            + "' has an inferred type; linked contract ABI requires explicit types");
        }
        if (ref.isStringLiteral()) return;
        String name = ref.name();
        if (!generics.contains(name) && !LINKABLE_CONTRACT_TYPES.contains(name)) {
            throw new IllegalArgumentException(
                    "imported module contract member '" + member + "' from '" + targetId
                            + "' references nominal type '" + name + "' without linker provenance; "
                            + "imported contract conformance fails closed until nominal type identities are linked");
        }
        for (Ast.TypeRef argument : ref.arguments()) {
            validatePortableContractType(argument, generics, targetId, member);
        }
    }

    private static String abiDigest(
            Ast.Program program, Set<Ast.Param> readSlots, Set<Ast.MethodDecl> writers) {
        StringBuilder abi = new StringBuilder("ores-abi-v5\n");
        abi.append("namespace=").append(program.namespace() == null ? "" : program.namespace()).append('\n');

        program.imports().stream().filter(ImportRules::isReexport)
                .map(use -> "reexport " + use.kind() + ' ' + use.namespace() + '=' + use.names()
                        + " from " + use.path() + '\n')
                .sorted().forEach(abi::append);

        for (Ast.ModuleDecl module : program.modules()) {
            abi.append("module ").append(module.name())
                    .append(" visibility=").append(module.visibility()).append('\n');
            for (String contract : module.contracts().stream()
                    .map(IncrementalCompiler::typeRef).sorted().toList()) {
                abi.append(" module-contract ").append(contract).append('\n');
            }
            for (Ast.Annotation annotation : module.annotations()) {
                if (annotation.name().equals("AdheresTo")) {
                    abi.append(" module-annotation AdheresTo:");
                    for (Ast.TypeRef arg : annotation.arguments()) abi.append(typeRef(arg)).append(',');
                    abi.append('\n');
                }
            }
            // Lexical declaration order is not public ABI. Keep each
            // declaration's internal parameter/member order and sort the
            // complete export entries to prevent false importer invalidation.
            List<String> declarations = new ArrayList<>();
            for (Ast.Decl decl : module.declarations()) {
                StringBuilder exported = new StringBuilder();
                appendAbi(exported, decl, readSlots, writers);
                if (!exported.isEmpty()) declarations.add(exported.toString());
            }
            declarations.stream().sorted().forEach(abi::append);
        }
        return digest(abi.toString());
    }

    private static void appendAbi(
            StringBuilder abi, Ast.Decl decl, Set<Ast.Param> readSlots, Set<Ast.MethodDecl> writers) {
        if (decl instanceof Ast.FunctionDecl fn) {
            if (fn.visibility() != Ast.Visibility.PUBLIC) return;
            abi.append(fn.actorKind()).append(' ');
            if (fn.async()) abi.append("async ");
            if (fn.generator()) abi.append("generator ");
            if (fn.structural()) abi.append("structural ");
            abi.append("suspends=").append(fn.suspends())
                    .append(" nonlexical=").append(fn.nonLexical())
                    .append(" trapped=").append(fn.trapped()).append(' ');
            abi.append(fn.kind()).append(" pub ").append(fn.name());
            appendGenericSpecs(abi, fn.genericSpecs());
            appendParams(abi, fn.parameters());
            for (int i = 0; i < fn.parameters().size(); i++) {
                if (readSlots.contains(fn.parameters().get(i))) abi.append(" read-loan#").append(i);
            }
            abi.append("=>").append(typeRef(fn.returnType()));
            appendEffects(abi, fn.effects());
            appendAnnotations(abi, fn.annotations());
            abi.append('\n');
            return;
        }
        if (decl instanceof Ast.ClassDecl klass) {
            if (klass.visibility() != Ast.Visibility.PUBLIC) return;
            abi.append(klass.actorKind()).append(" pub class ").append(klass.name())
                    .append(" abstract=").append(klass.isAbstract())
                    .append(" concurrency=").append(klass.actorConcurrency().transport())
                    .append('/').append(klass.actorConcurrency().requestConcurrency())
                    .append('/').append(klass.actorConcurrency().messageConcurrency())
                    .append('/').append(klass.actorConcurrency().serialReceive())
                    .append('/').append(klass.actorConcurrency().unaryHttp());
            appendAnnotations(abi, klass.annotations());
            appendGenerics(abi, klass.genericParameters());
            abi.append(" extends ");
            for (Ast.TypeRef parent : klass.parents()) abi.append(typeRef(parent)).append(',');
            abi.append(" implements ");
            for (Ast.TypeRef iface : klass.interfaces()) abi.append(typeRef(iface)).append(',');
            abi.append('\n');
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                // These are capabilities and process-isolation guarantees, not
                // implementation details. If they change, importers must never
                // reuse a previously admitted actor send/receive type judgment.
                Ast.ActorMessageContract contract = klass.actorMessageContract();
                abi.append(" actor-DATA-receives=")
                        .append(contract.receives() == null ? "<undeclared>"
                                : typeRef(contract.receives()))
                        .append(" sends=")
                        .append(contract.sends() == null ? "<undeclared>"
                                : typeRef(contract.sends()));
                if (contract.emits() != null)
                    abi.append(" emits=").append(typeRef(contract.emits()));
                abi.append('\n');
                Ast.ActorConcurrency policy = klass.actorConcurrency();
                abi.append(" actor-policy=")
                        .append(policy.transport()).append(':')
                        .append(policy.requestConcurrency()).append(':')
                        .append(policy.messageConcurrency()).append(':')
                        .append(policy.serialReceive()).append(':').append(policy.unaryHttp()).append('\n');
                for (Ast.ProtectedStateField state : klass.sealedStateFields()) {
                    abi.append(" sealed-state=")
                            .append(state.name()).append(':')
                            .append(typeRef(state.type())).append(':')
                            .append(state.bindingKind()).append('\n');
                }
            }
            // Computed class indexing is checked against the complete instance-field
            // domain, not only the public ABI surface. The first non-public field
            // changes an external dynamic receiver[key] from safe to rejected, so
            // that safety-domain transition must invalidate linked dependents.
            if (klass.actorKind() == Ast.ActorKind.NONE) {
                boolean hasNonPublicComputedIndexField = klass.fields().stream()
                        .anyMatch(field -> field.visibility() != Ast.Visibility.PUBLIC);
                abi.append(" computed-index-has-nonpublic-field=")
                        .append(hasNonPublicComputedIndexField)
                        .append('\n');
            }
            if (klass.constructor() != null
                    && klass.constructor().visibility() == Ast.Visibility.PUBLIC) {
                abi.append(" constructor");
                appendParams(abi, klass.constructor().parameters());
                appendAnnotations(abi, klass.constructor().annotations());
                abi.append('\n');
            } else if (klass.constructor() == null) {
                // Legacy synthesized constructors are externally visible when
                // their class is public; all positional field slots affect ABI.
                abi.append(" synthesized-constructor(");
                for (Ast.FieldDecl field : klass.fields()) {
                    abi.append(field.type() == null
                            ? "<inferred:" + field.initializer() + ">"
                            : typeRef(field.type())).append(',');
                }
                abi.append(")\n");
            }
            for (Ast.FieldDecl field : klass.fields()) {
                String fromJsonKey = AnnotationExpander.fromJsonKey(field);
                if (fromJsonKey != null) {
                    abi.append(" from-json ")
                            .append(field.name()).append('=')
                            .append(fromJsonKey.length()).append(':').append(fromJsonKey)
                            .append(':').append(field.type() == null ? "<inferred>" : typeRef(field.type())).append('\n');
                }
                if (field.visibility() != Ast.Visibility.PUBLIC) continue;
                abi.append(" field ").append(field.bindingKind()).append(' ')
                        .append(field.type() == null ? "<inferred:" + field.initializer() + ">" : typeRef(field.type()))
                        .append(' ').append(field.name()).append(" mutableReferent=")
                        .append(field.mutableReferent());
                appendAnnotations(abi, field.annotations());
                abi.append('\n');
            }
            List<String> methodEntries = new ArrayList<>();
            for (Ast.MethodDecl method : klass.methods()) {
                if (method.visibility() != Ast.Visibility.PUBLIC) continue;
                methodEntries.add(classMethodAbi(method, readSlots, writers));
            }
            methodEntries.stream().sorted().forEach(abi::append);
            return;
        }
        if (decl instanceof Ast.InterfaceDecl iface) {
            // Private contracts/traits/interfaces are not part of the imported ABI.
            if (iface.visibility() != Ast.Visibility.PUBLIC) return;
            abi.append(iface.declarationKind().name().toLowerCase()).append(' ')
                    .append(iface.visibility()).append(' ').append(iface.name())
                    .append(" moduleContract=").append(iface.moduleContract());
            appendGenerics(abi, iface.genericParameters());
            abi.append(" extends ");
            for (Ast.TypeRef parent : iface.parents()) abi.append(typeRef(parent)).append(',');
            abi.append('\n');
            List<String> memberEntries = new ArrayList<>();
            for (Ast.InterfaceMember member : iface.members()) {
                if (member instanceof Ast.InterfaceFunctionDecl fn) {
                    memberEntries.add(interfaceFunctionAbi(fn));
                } else if (member instanceof Ast.InterfaceActorDecl actor) {
                    // A required nominal actor is contract ABI even though it
                    // contributes no ordinary module-value member.
                    memberEntries.add(" contract-actor " + actor.name() + "\n");
                } else if (member instanceof Ast.InterfaceActorMethodDecl method) {
                    StringBuilder signature = new StringBuilder(" contract-actor-mtd ");
                    signature.append(method.visibility()).append(' ')
                            .append(method.actorName()).append('.').append(method.name())
                            .append("#arity").append(method.parameters().size());
                    appendParams(signature, method.parameters());
                    signature.append("=>").append(typeRef(method.returnType())).append('\n');
                    memberEntries.add(signature.toString());
                } else if (member instanceof Ast.InterfaceFieldDecl field) {
                    String requirement = iface.moduleContract()
                            ? (field.bindingKind() == null ? "readable"
                                    : "rebindable=" + (field.bindingKind() == Ast.BindingKind.LET)
                                            + ",mutableReferent=" + field.mutableReferent())
                            : "mutableReferent=" + field.mutableReferent();
                    memberEntries.add(" iface-field " + requirement + " " + field.name()
                            + ":" + typeRef(field.type()) + "\n");
                }
            }
            memberEntries.stream().sorted().forEach(abi::append);
            return;
        }
        if (decl instanceof Ast.TypeAliasDecl alias) {
            if (alias.visibility() != Ast.Visibility.PUBLIC) return;
            abi.append("pub type ").append(alias.name());
            appendGenerics(abi, alias.genericParameters());
            abi.append('=').append(typeRef(alias.target())).append('\n');
            return;
        }
        if (decl instanceof Ast.FieldDecl field && field.visibility() == Ast.Visibility.PUBLIC) {
            abi.append("binding ").append(field.bindingKind()).append(' ')
                    .append(field.type() == null ? "<inferred:" + field.initializer() + ">" : typeRef(field.type()))
                    .append(' ').append(field.name()).append(" mutableReferent=")
                    .append(field.mutableReferent());
            appendAnnotations(abi, field.annotations());
            abi.append('\n');
        }
    }

    private static String classMethodAbi(
            Ast.MethodDecl method, Set<Ast.Param> readSlots, Set<Ast.MethodDecl> writers) {
        StringBuilder out = new StringBuilder();
        if (method.async()) out.append("async ");
        if (method.structural()) out.append("structural ");
        out.append("suspends=").append(method.suspends())
                .append(" abstract=").append(method.isAbstract())
                .append(" critical=").append(method.critical())
                .append(" receiver=").append(typeRef(method.explicitReceiverType()));
        if (writers.contains(method)) out.append(" writes-self");
        out.append(method.isStatic() ? " static-fnc " : " method ")
                .append(method.name())
                .append("#arity").append(method.arity());
        appendGenerics(out, method.genericParameters());
        appendParams(out, method.parameters());
        for (int i = 0; i < method.parameters().size(); i++) {
            if (readSlots.contains(method.parameters().get(i))) out.append(" read-loan#").append(i);
        }
        out.append("=>").append(typeRef(method.returnType()));
        appendEffects(out, method.effects());
        appendAnnotations(out, method.annotations());
        out.append('\n');
        return out.toString();
    }

    private static String interfaceFunctionAbi(Ast.InterfaceFunctionDecl fn) {
        StringBuilder out = new StringBuilder();
        if (fn.structural()) out.append("structural ");
        if (fn.mutableReceiver()) out.append("mut-self ");
        if (fn.suspends()) out.append("susp ");
        out.append(" iface-fnc ").append(fn.name())
                .append("#arity").append(fn.parameters().size());
        appendGenerics(out, fn.genericParameters());
        appendParams(out, fn.parameters());
        out.append("=>").append(typeRef(fn.returnType()));
        appendEffects(out, fn.effects());
        out.append('\n');
        return out.toString();
    }

    /** Generic defaults and bounds are public source-ABI, even when execution is erased. */
    private static void appendGenericSpecs(
            StringBuilder abi, List<Ast.GenericParameter> specs) {
        abi.append('<');
        for (Ast.GenericParameter spec : specs) {
            abi.append(spec.name());
            if (spec.bound() != null) abi.append(':').append(spec.bound());
            if (spec.defaultType() != null) {
                abi.append('=').append(typeRef(spec.defaultType()));
            }
            abi.append(',');
        }
        abi.append('>');
    }

    private static void appendGenerics(StringBuilder abi, List<String> generics) {
        abi.append('<');
        for (String generic : generics) abi.append(generic).append(',');
        abi.append('>');
    }

    private static void appendParams(StringBuilder abi, List<Ast.Param> params) {
        abi.append('(');
        for (Ast.Param param : params) {
            if (param.structural()) abi.append("structural ");
            abi.append(typeRef(param.type()));
            if (param.mutable()) abi.append(" mut");
            if (param.consuming()) abi.append(" take!");
            // Decides whether a caller may write `take!`, so callers must be checked again.
            if (param.receives() != null) abi.append(' ').append(param.receives());
            // Named arguments make source parameter names observable API.
            appendLengthPrefixed(abi, param.name());
            // A caller that leaves the argument out has this value compiled into it.
            if (param.defaultValue() != null) appendLengthPrefixed(abi.append(" default "), param.defaultValue().toString());
            abi.append(',');
        }
        abi.append(')');
    }

    private static void appendLengthPrefixed(StringBuilder abi, String value) {
        if (value == null) {
            abi.append("-1:");
        } else {
            abi.append(value.length()).append(':').append(value);
        }
    }

    private static void appendEffects(StringBuilder abi, Ast.EffectSpec effects) {
        abi.append(" effects[throws=");
        effects.throwsTypes().stream().map(IncrementalCompiler::typeRef).sorted()
                .forEach(type -> appendLengthPrefixed(abi, type));
        abi.append(",raises=");
        effects.raisesTypes().stream().map(IncrementalCompiler::typeRef).sorted()
                .forEach(type -> appendLengthPrefixed(abi, type));
        abi.append(",panics=");
        effects.panicsTypes().stream().map(IncrementalCompiler::typeRef).sorted()
                .forEach(type -> appendLengthPrefixed(abi, type));
        abi.append(']');
    }

    private static void appendAnnotations(StringBuilder abi, List<Ast.Annotation> annotations) {
        abi.append(" annotations[");
        for (Ast.Annotation annotation : annotations) {
            appendLengthPrefixed(abi, annotation.name());
            abi.append('(');
            for (Ast.TypeRef argument : annotation.arguments()) {
                appendLengthPrefixed(abi, typeRef(argument));
            }
            abi.append(')');
        }
        abi.append(']');
    }

    private static String typeRef(Ast.TypeRef ref) {
        if (ref == null) return "<inferred>";
        if (ref.isStringLiteral()) return "'" + ref.stringLiteralValue() + "'";
        StringBuilder out = new StringBuilder(ref.name());
        if (ref.inferArguments()) return out.append("<>").toString();
        if (!ref.arguments().isEmpty()) {
            out.append('<');
            for (Ast.TypeRef arg : ref.arguments()) out.append(typeRef(arg)).append(',');
            out.append('>');
        }
        return out.toString();
    }

    private static Set<String> resolveDependencies(String unitId, Ast.Program program, Set<String> available) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        Path parent = Path.of(unitId).getParent();
        for (Ast.ImportDecl imported : program.imports()) {
            String raw = imported.path().replace('\\', '/');
            Path candidatePath = raw.startsWith(".")
                    ? (parent == null ? Path.of(raw) : parent.resolve(raw)).normalize()
                    : Path.of(raw).normalize();
            String candidate = normalizeUnitId(candidatePath.toString());
            if (!available.contains(candidate) && !candidate.endsWith(".ores") && available.contains(candidate + ".ores")) {
                candidate += ".ores";
            }
            if (available.contains(candidate)) {
                result.add(candidate);
            } else if (raw.startsWith(".")) {
                throw new IllegalArgumentException("relative import '" + imported.path() + "' from '" + unitId
                        + "' does not resolve to a supplied Oreslang source unit");
            }
        }
        return Set.copyOf(result);
    }

    private static Map<String, Map<String, String>> normalizeImportResolutions(
            Map<String, Map<String, String>> importResolutions) {
        LinkedHashMap<String, Map<String, String>> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> importer : importResolutions.entrySet()) {
            String importerId = normalizeUnitId(importer.getKey());
            if (importer.getValue() == null) {
                throw new IllegalArgumentException("import resolution map cannot be null for '" + importerId + "'");
            }
            LinkedHashMap<String, String> imports = new LinkedHashMap<>();
            for (Map.Entry<String, String> resolution : importer.getValue().entrySet()) {
                if (resolution.getKey() == null || resolution.getKey().isBlank()) {
                    throw new IllegalArgumentException("resolved import path cannot be blank");
                }
                String targetId = normalizeUnitId(resolution.getValue());
                String previous = imports.putIfAbsent(resolution.getKey(), targetId);
                if (previous != null && !previous.equals(targetId)) {
                    throw new IllegalArgumentException(
                            "conflicting resolved import '" + resolution.getKey() + "' for '" + importerId + "'");
                }
            }
            if (normalized.putIfAbsent(importerId, Map.copyOf(imports)) != null)
                throw new IllegalArgumentException("duplicate normalized importer '" + importerId + "'");
        }
        return Map.copyOf(normalized);
    }

    private static Map<String, Set<String>> reverseDependencies(Map<String, Set<String>> dependencies) {
        LinkedHashMap<String, Set<String>> reverse = new LinkedHashMap<>();
        for (String id : dependencies.keySet()) reverse.put(id, new LinkedHashSet<>());
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            for (String dependency : entry.getValue()) {
                reverse.computeIfAbsent(dependency, ignored -> new LinkedHashSet<>()).add(entry.getKey());
            }
        }
        LinkedHashMap<String, Set<String>> frozen = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : reverse.entrySet()) frozen.put(entry.getKey(), Set.copyOf(entry.getValue()));
        return Map.copyOf(frozen);
    }

    private static String packageId(String unitId) {
        // A source namespace is a compile-time name, not ownership authority.
        // Until a verified manifest-defined multi-file PackageInstanceId is
        // plumbed through this compiler, every code unit owns an independent
        // singleton package. In particular, two unrelated dependencies that
        // both spell "namespace billing;" must NEVER share a packageId.
        //
        // Preserve the exact normalized source-unit identity, including the
        // suffix, to avoid collisions between different source kinds.
        return "file:" + normalizeUnitId(unitId);
    }

    private static String normalizeUnitId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("source unit id cannot be blank");
        return Path.of(id).normalize().toString().replace('\\', '/');
    }

    private static String digest(String source) {
        return NamespaceArtifactIdentity.sourceDigest(source);
    }

    public record CompiledUnit(
            String unitId,
            String packageId,
            String namespace,
            String sourceDigest,
            String abiDigest,
            Set<String> dependencies,
            String sourceText,
            Ast.Program program,
            TypeChecker.BufferedStdioParkingProof bufferedStdioProof,
            TypeChecker.RequestEffectFacts requestEffects,
            List<OwnershipChecker.ImportedCallUnderLoan> importedCallsUnderLoan,
            RuntimeParkingLoanGraph waitingCalls) {
        public CompiledUnit(String unitId, String packageId, String namespace, String sourceDigest,
                            String abiDigest, Set<String> dependencies, String sourceText,
                            Ast.Program program, TypeChecker.BufferedStdioParkingProof proof) {
            this(unitId, packageId, namespace, sourceDigest, abiDigest, dependencies, sourceText, program, proof, null, List.of(), null);
        }
        public CompiledUnit(String unitId, String packageId, String namespace, String sourceDigest,
                            String abiDigest, Set<String> dependencies, String sourceText,
                            Ast.Program program) {
            this(unitId, packageId, namespace, sourceDigest, abiDigest, dependencies,
                    sourceText, program, null);
        }

        public CompiledUnit {
            dependencies = Set.copyOf(dependencies);
            importedCallsUnderLoan = List.copyOf(importedCallsUnderLoan);
            if (requestEffects != null && !requestEffects.belongsTo(program))
                throw new IllegalArgumentException("request effect proof does not bind this checked unit");
            if (bufferedStdioProof != null && (!bufferedStdioProof.closedExecutable()
                    || bufferedStdioProof.program() != program))
                throw new IllegalArgumentException("buffered stdio proof does not bind this checked unit");
        }
    }

    public record BuildResult(
            Map<String, CompiledUnit> units,
            Set<String> rebuiltUnits,
            Set<String> reusedUnits,
            List<List<String>> initializationGroups,
            Set<String> reparsedUnits) {
        /**
         * Interface digest per (package, namespace): the member units' ABI
         * digests in unit order. An importer of a namespace needs re-checking
         * only when this digest changes.
         */
        public Map<NamespaceArtifactIdentity.Key, String> structuredNamespaceInterfaces() {
            Map<NamespaceArtifactIdentity.Key, Map<String, String>> grouped = new java.util.TreeMap<>();
            for (CompiledUnit unit : units.values()) {
                var key = new NamespaceArtifactIdentity.Key(unit.packageId(), unit.namespace());
                grouped.computeIfAbsent(key, ignored -> new java.util.TreeMap<>())
                        .put(unit.unitId(), unit.abiDigest());
            }
            Map<NamespaceArtifactIdentity.Key, String> out = new LinkedHashMap<>();
            grouped.forEach((key, members) -> out.put(key, NamespaceArtifactIdentity.namespaceInterface(key, members)));
            return Map.copyOf(out);
        }

        public Map<String, String> namespaceInterfaces() {
            Map<String, String> out = new LinkedHashMap<>();
            structuredNamespaceInterfaces().forEach((key, value) -> out.put(key.displayKey(), value));
            return Map.copyOf(out);
        }

        /** Interface digest per package, over structured namespace identities. */
        public Map<String, String> packageInterfaces() {
            Map<String, Map<NamespaceArtifactIdentity.Key, String>> grouped = new java.util.TreeMap<>();
            structuredNamespaceInterfaces().forEach((key, value) ->
                    grouped.computeIfAbsent(key.packageId(), ignored -> new java.util.TreeMap<>()).put(key, value));
            Map<String, String> out = new LinkedHashMap<>();
            grouped.forEach((pkg, members) -> out.put(pkg, NamespaceArtifactIdentity.packageInterface(pkg, members)));
            return Map.copyOf(out);
        }

        /** (package#namespace) display groups that contain a re-checked unit. */
        public Set<String> rebuiltNamespaces() {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            for (String id : rebuiltUnits) {
                CompiledUnit unit = units.get(id);
                if (unit != null) out.add(new NamespaceArtifactIdentity.Key(unit.packageId(), unit.namespace()).displayKey());
            }
            return Set.copyOf(out);
        }
        public BuildResult {
            units = Map.copyOf(units);
            rebuiltUnits = Set.copyOf(rebuiltUnits);
            reusedUnits = Set.copyOf(reusedUnits);
            reparsedUnits = Set.copyOf(reparsedUnits);
            initializationGroups = initializationGroups.stream()
                    .map(List::copyOf)
                    .toList();
        }

        /** Backward-compatible constructor for callers that track only checked units. */
        public BuildResult(
                Map<String, CompiledUnit> units,
                Set<String> rebuiltUnits,
                Set<String> reusedUnits,
                List<List<String>> initializationGroups) {
            this(units, rebuiltUnits, reusedUnits, initializationGroups, Set.of());
        }

        /** Backward-compatible constructor for callers that do not need lifecycle planning. */
        public BuildResult(
                Map<String, CompiledUnit> units,
                Set<String> rebuiltUnits,
                Set<String> reusedUnits) {
            this(units, rebuiltUnits, reusedUnits, List.of(), Set.of());
        }

        public boolean rebuilt(String unitId) { return rebuiltUnits.contains(normalizeUnitId(unitId)); }
        public boolean reused(String unitId) { return reusedUnits.contains(normalizeUnitId(unitId)); }

        /**
         * Flattens the dependency-first SCC plan. Units in the same inner list
         * form one load barrier: all of them must be linked before the first
         * init hook in that group executes.
         */
        public List<String> initializationOrder() {
            return initializationGroups.stream().flatMap(List::stream).toList();
        }
    }
}
