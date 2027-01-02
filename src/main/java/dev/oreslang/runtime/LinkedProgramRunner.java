package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import dev.oreslang.config.OresProjectConfig;
import dev.oreslang.config.PackageGraph;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.interop.MixedInteropBridge;
import dev.oreslang.interop.MixedJavaCompiler;
import dev.oreslang.interop.MixedSourceUnit;
import dev.oreslang.nodes.OresEvalRootNode;
import dev.oreslang.parser.Parser;
import dev.oreslang.stdlib.CoreLibrarySources;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Host-side multi-file loader.
 *
 * Oreslang code-unit identity comes exclusively from the canonical Unix-style
 * filesystem path. Mixed .ores/.java files are split before parsing; no
 * source-level module declaration is synthesized.
 */
public final class LinkedProgramRunner {
    private LinkedProgramRunner() { }

    /**
     * Build an immutable, capability-filtered Graal environment snapshot.
     * Keys denied by either coarse isolate policy or scoped permissions are
     * never read from the supplied host map. Values are bounded before they
     * cross into a guest context. The caller supplies the map; this method
     * never calls System.getenv or infers ambient authority.
     */
    static Map<String, String> admittedGuestEnvironment(
            IsolatePolicy policy, RuntimePermissions permissions,
            Map<String, String> environment) {
        java.util.Objects.requireNonNull(policy);
        java.util.Objects.requireNonNull(permissions);
        java.util.Objects.requireNonNull(environment);
        if (!policy.capabilities().contains(IsolatePolicy.Capability.ENVIRONMENT)) {
            return Map.of();
        }

        LinkedHashMap<String, String> selected = new LinkedHashMap<>();
        long aggregateBytes = 0;
        for (String name : environment.keySet()) {
            // Unsupported spellings never become guest-visible, even if the
            // embedding host supplied a broad allow wildcard.
            if (name == null) continue;
            try {
                NativeIo.validateEnvName(name);
            } catch (IllegalArgumentException invalidName) {
                continue;
            }
            if (!permissions.allows(RuntimePermissions.Permission.ENV, name)) continue;
            // Deliberately after both checks: do not invoke denied-key value
            // lookups, which could be expensive or backed by host secrets.
            String value = environment.get(name);
            if (value == null) {
                throw new IllegalArgumentException("environment snapshot contains a null authorized value");
            }
            NativeIo.validateEnvValue(value);
            if (selected.size() >= 512) {
                throw new IllegalArgumentException("environment snapshot key limit exceeded");
            }
            aggregateBytes += value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (aggregateBytes > 1024L * 1024L) {
                throw new IllegalArgumentException("environment snapshot byte budget exceeded");
            }
            selected.put(name, value);
        }
        return Map.copyOf(selected);
    }

    /** Host-owned exit status: embedding callers must never be forcibly terminated. */
    public record RunResult(IncrementalCompiler.BuildResult build, int exitStatus) { }

    /** Parses/type-checks the reachable Ores graph and javac-checks mixed Java source. */
    public static IncrementalCompiler.BuildResult validate(Path entryFile) throws IOException {
        return validate(entryFile, System.getenv());
    }

    /**
     * Single-source check against compiler-owned libraries only: a source
     * whose every import names a core/alloc/std unit is linked with those
     * units' checked interfaces (no filesystem, project or package lookup).
     * Returns null when any import needs project resolution, so callers keep
     * their opaque single-unit behaviour.
     */
    public static Ast.Program checkAgainstCompilerLibraries(String source) {
        Ast.Program program = Parser.parse(source);
        if (program.imports().isEmpty()) return null;
        String id = "@source/inline.atto";
        LinkedHashMap<String, MixedSourceUnit> units = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, String>> importResolutions = new LinkedHashMap<>();
        SourceAdmissionBudget budget = new SourceAdmissionBudget();
        try {
            for (Ast.ImportDecl imported : program.imports()) {
                ImportRules.validate(imported);
                String path = imported.path();
                if (CoreLibrarySources.isLayeredLibraryImport(path)) {
                    CoreLibrarySources.LibraryUnit library = CoreLibrarySources.libraryUnit(path);
                    recordImportResolution(importResolutions, id, path, library.unitId());
                    collectLayeredLibraryClosure(library, units, importResolutions, budget, 1);
                } else if (CoreLibrarySources.isStdImport(path)) {
                    recordImportResolution(importResolutions, id, path, CoreLibrarySources.unitId(path));
                    collectStdImportClosure(path, units, importResolutions, budget, 1);
                } else if (CoreLibrarySources.isOresCoreImport(path)) {
                    recordImportResolution(importResolutions, id, path, CoreLibrarySources.oresCoreUnitId(path));
                    collectOresCoreImportClosure(path, units, importResolutions, budget, 1);
                } else {
                    return null;
                }
            }
        } catch (IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
        LinkedHashMap<String, String> sources = new LinkedHashMap<>();
        sources.put(id, source);
        sources.putAll(oresSources(units));
        IncrementalCompiler.BuildResult build = new IncrementalCompiler().compile(sources, importResolutions);
        return build.units().get(id).program();
    }

    public static IncrementalCompiler.BuildResult validate(
            Path entryFile,
            Map<String, String> environment) throws IOException {
        return validate(entryFile, environment, null, PermissionCheckMode.COMPILE);
    }

    public static IncrementalCompiler.BuildResult validate(
            Path entryFile,
            Map<String, String> environment,
            IsolatePolicy policy,
            PermissionCheckMode permissionCheckMode) throws IOException {
        return validate(entryFile, environment, policy, permissionCheckMode, false);
    }

    public static IncrementalCompiler.BuildResult validate(
            Path entryFile, Map<String, String> environment, IsolatePolicy policy,
            PermissionCheckMode permissionCheckMode, boolean strictStandaloneAtto) throws IOException {
        return validate(entryFile, environment, policy, permissionCheckMode, strictStandaloneAtto, null);
    }

    /** Warnings go to {@code err}, or to the host process's error stream when it is null. */
    public static IncrementalCompiler.BuildResult validate(
            Path entryFile, Map<String, String> environment, IsolatePolicy policy,
            PermissionCheckMode permissionCheckMode, boolean strictStandaloneAtto,
            OutputStream err) throws IOException {
        return validateGraph(entryFile, environment, policy, permissionCheckMode,
                strictStandaloneAtto, false, true, err).build();
    }

    /** The checked source graph and exact package edges used by offline emitters. */
    public record StaticSourceGraph(IncrementalCompiler.BuildResult build,
                                    Map<String, Map<String, String>> resolutions) { }

    public static StaticSourceGraph validateStaticSourceGraph(Path entryFile,
                                                              Map<String, String> environment) throws IOException {
        return validateStaticSourceGraph(entryFile, environment, null);
    }

    /** Warnings go to {@code err}, or to the host process's error stream when it is null. */
    public static StaticSourceGraph validateStaticSourceGraph(
            Path entryFile, Map<String, String> environment, OutputStream err) throws IOException {
        return validateGraph(entryFile, environment, null, PermissionCheckMode.COMPILE, false, true, true, err);
    }

    /**
     * The same graph with the ordinary type and ownership checks, for a direct
     * compiler that itself refuses every value other than int, bool, String
     * and the classes of the program. The strict profile would also refuse
     * {@code throw!} and the number in a message.
     */
    public static StaticSourceGraph validateCheckedSourceGraph(Path entryFile,
                                                               Map<String, String> environment) throws IOException {
        return validateCheckedSourceGraph(entryFile, environment, null);
    }

    /** Warnings go to {@code err}, or to the host process's error stream when it is null. */
    public static StaticSourceGraph validateCheckedSourceGraph(
            Path entryFile, Map<String, String> environment, OutputStream err) throws IOException {
        return validateGraph(entryFile, environment, null, PermissionCheckMode.COMPILE, false, true, false, err);
    }

    private static StaticSourceGraph validateGraph(
            Path entryFile, Map<String, String> environment, IsolatePolicy policy,
            PermissionCheckMode permissionCheckMode, boolean strictStandaloneAtto,
            boolean staticSourceOnly, boolean strictStatic, OutputStream err) throws IOException {
        Path entry = entryFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(entry)) throw new IllegalArgumentException("not a file: " + entry);

        LinkedHashMap<String, MixedSourceUnit> units = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, String>> importResolutions = new LinkedHashMap<>();
        // The v2 legacy manifest is an explicit closed scalar namespace
        // profile. Use the same compiler and policy-controlled runner below.
        if (strictStandaloneAtto) PinnedNamespaceFilePlan.rejectForStrictStandalone(entryFile);
        PackageLayout pinnedLayout = strictStandaloneAtto ? null
                : PinnedNamespaceFilePlan.loadIfPresent(entryFile, units, importResolutions);
        if (pinnedLayout == null) {
            OresProjectConfig projectConfig = OresProjectConfig.discover(entry, environment);
            projectConfig.requireStdJavaBackend();
            if (strictStandaloneAtto) collectStrictStandaloneAtto(entry, units);
            else {
                PackageGraph packages = PackageGraph.load(projectConfig);
                printWarnings(packages, err);
                collectImportClosure(entry, units, projectConfig, packages,
                        packages == null ? null : packages.root(), importResolutions,
                        new SourceAdmissionBudget(), 0);
            }
        }
        ensureJavaEntryContainsOres(entry, units);

        if (staticSourceOnly && units.values().stream().anyMatch(MixedSourceUnit::hasJavaSource)) {
            throw new IllegalArgumentException("ATTO_STATIC_SOURCE_GRAPH: mixed Java source is unsupported");
        }
        if (policy != null) {
            boolean hasJavaSource = units.values().stream().anyMatch(MixedSourceUnit::hasJavaSource);
            if (hasJavaSource) {
                policy.require(IsolatePolicy.Capability.JAVA_SOURCE_INTEROP, "mixed Java/Ores source islands");
                policy.require(IsolatePolicy.Capability.JAVA_INTEROP, "mixed Java/Ores object interop");
                if (policy.adversarial()) {
                    throw new SecurityException("mixed Java/Ores source islands are disabled for adversarial isolates");
                }
            }
        }

        Map<String, String> sources = oresSources(units);
        boolean strictSources = strictStandaloneAtto || staticSourceOnly && strictStatic;
        Map<String, Ast.Program> programs = staticSourceOnly ? parsePrograms(sources, false) : null;
        if (staticSourceOnly && programs.values().stream().flatMap(program -> program.imports().stream())
                .anyMatch(imported -> ImportRules.isJavaPath(imported.path()))) {
            throw new IllegalArgumentException("ATTO_STATIC_SOURCE_GRAPH: Java host imports are unsupported");
        }
        IncrementalCompiler compiler = new IncrementalCompiler();
        PackageLayout layout = pinnedLayout == null ? PackageLayout.NONE : pinnedLayout;
        IncrementalCompiler.BuildResult build = !staticSourceOnly && permitsLinkedBufferedStdio(entry, units, policy)
                ? IncrementalCompiler.compileLinkedSuspendingStdio(
                        sources, importResolutions, strictStandaloneAtto, layout, unitId(entry))
                : staticSourceOnly && strictStatic
                        ? IncrementalCompiler.compileStrictAttoForStaticAot(sources, importResolutions, layout)
                        : strictSources
                            ? compiler.compileStrictAtto(sources, importResolutions, layout)
                            : compiler.compile(sources, importResolutions, layout);
        if (programs == null) {
            programs = policy == null ? parseJavaFacades(units, strictSources)
                    : parsePrograms(sources, strictSources);
        }
        if (policy != null) {
            for (Ast.Program program : programs.values()) {
                CapabilityChecker.check(program, policy, permissionCheckMode);
            }
        }
        Map<String, Map<String, String>> resolved = new LinkedHashMap<>();
        importResolutions.forEach((id, targets) -> resolved.put(id, Map.copyOf(targets)));
        StaticSourceGraph graph = new StaticSourceGraph(build, Map.copyOf(resolved));
        if (staticSourceOnly) return graph;
        try (MixedJavaCompiler.Compilation ignored = MixedJavaCompiler.compile(new ArrayList<>(units.values()), programs)) {
            return graph;
        }
    }

    public static IncrementalCompiler.BuildResult run(
            Path entryFile,
            IsolatePolicy policy,
            ExecutionProfile executionProfile,
            OutputStream out,
            OutputStream err) throws IOException {
        return run(entryFile, policy, executionProfile, Set.of(), System.getenv(), out, err);
    }

    public static IncrementalCompiler.BuildResult run(
            Path entryFile,
            IsolatePolicy policy,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            OutputStream out,
            OutputStream err) throws IOException {
        return run(
                entryFile,
                policy,
                executionProfile,
                allowedHostClasses,
                System.getenv(),
                out,
                err);
    }

    public static IncrementalCompiler.BuildResult run(
            Path entryFile,
            IsolatePolicy policy,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            Map<String, String> environment,
            OutputStream out,
            OutputStream err) throws IOException {
        return run(
                entryFile,
                policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()),
                PermissionCheckMode.COMPILE,
                executionProfile,
                allowedHostClasses,
                environment,
                out,
                err);
    }

    public static IncrementalCompiler.BuildResult run(
            Path entryFile,
            IsolatePolicy policy,
            RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            Map<String, String> environment,
            OutputStream out,
            OutputStream err) throws IOException {
        return runWithExitStatus(entryFile, policy, permissions, permissionCheckMode,
                executionProfile, allowedHostClasses, environment, out, err).build();
    }

    public static RunResult runWithExitStatus(
            Path entryFile,
            IsolatePolicy policy,
            ExecutionProfile profile,
            OutputStream out,
            OutputStream err) throws IOException {
        return runWithExitStatus(entryFile, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()),
                PermissionCheckMode.COMPILE, profile, Set.of(), System.getenv(), out, err);
    }

    /**
     * Explicit trusted-embedding entrypoint. The service is consumed by the
     * first OresContext initialized on the calling thread, exactly once.
     * No class lookup, polyglot bindings or JNI pointers are exposed to guests.
     * Guest execution still needs a typed compiler/evaluator intrinsic.
     */
    public static RunResult runWithExitStatus(
            Path entryFile,
            IsolatePolicy policy,
            RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            Map<String, String> environment,
            OutputStream out,
            OutputStream err,
            WorkflowHostServiceRegistry.Service trustedWorkflowService) throws IOException {
        return runWithExitStatusInternal(entryFile, policy, permissions,
                permissionCheckMode, executionProfile, allowedHostClasses,
                environment, out, err, trustedWorkflowService, null, false);
    }

    public static RunResult runWithExitStatus(
            Path entryFile,
            IsolatePolicy policy,
            RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            Map<String, String> environment,
            OutputStream out,
            OutputStream err) throws IOException {
        return runWithExitStatusInternal(entryFile, policy, permissions,
                permissionCheckMode, executionProfile, allowedHostClasses,
                environment, out, err, null, null, false);
    }

    /** Explicit host input admission; existing embedding APIs retain empty stdin. */
    public static RunResult runWithInput(
            Path entryFile, IsolatePolicy policy, RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode, ExecutionProfile executionProfile,
            Set<String> allowedHostClasses, Map<String, String> environment,
            InputStream input, OutputStream out, OutputStream err) throws IOException {
        policy.require(IsolatePolicy.Capability.STDIN, "host stdin admission");
        return runWithExitStatusInternal(entryFile, policy, permissions,
                permissionCheckMode, executionProfile, allowedHostClasses,
                environment, out, err, null, java.util.Objects.requireNonNull(input), false);
    }

    /**
     * Explicit compiler-host qualification only. The normal linked and strict
     * standalone compiler admission paths remain unchanged. No implicit
     * fallback, host imports, source cache or ambient guest environment.
     */
    public static int qualifyClosedBufferedStdio(
            Path entryFile, String sourceText, IsolatePolicy policy,
            RuntimePermissions permissions, PermissionCheckMode permissionCheckMode,
            ExecutionProfile profile, OutputStream out, OutputStream err) throws IOException {
        Path entry = entryFile.toAbsolutePath().normalize();
        if (!entry.toString().endsWith(".atto") || !Files.isRegularFile(entry)
                || sourceText == null) {
            throw new IllegalArgumentException("closed buffered stdio requires explicit .atto source");
        }
        PinnedNamespaceFilePlan.rejectForStrictStandalone(entryFile);
        policy.require(IsolatePolicy.Capability.STDOUT, "closed buffered stdio qualification");
        // This host-only lane uses a thread-confined proof. Do not presume
        // the lease crosses an adversarial isolate/process boundary.
        if (policy.adversarial()) {
            throw new IllegalArgumentException("closed buffered stdio qualification does not support adversarial isolates");
        }
        String id = unitId(entry);
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, id)
                .mimeType(OresLanguage.MIME_TYPE).cached(false).buildLiteral();
        Context.Builder builder = policy.restrictedContextBuilder(
                profile, Set.of(), permissions, permissionCheckMode)
                .out(forwardingStream(java.util.Objects.requireNonNull(out)))
                .err(forwardingStream(java.util.Objects.requireNonNull(err)));
        // This explicit host qualification can intentionally use the no-JIT
        // native interpreter. Build-info still reports that distinction.
        // Do not suppress other engine diagnostics or guest failures.
        if (!profile.guestJitAllowed()) builder.option("engine.WarnInterpreterOnly", "false");
        int result;
        try (Context context = builder.build();
             OresLanguage.PrecheckedProgramScope ignored = OresLanguage.openClosedBufferedStdio(id, sourceText)) {
            result = requireExitStatus(context.eval(source));
        }
        // Context.close drains accepted records before status reaches OresMain.
        return result;
    }

    /** Explicit strict standalone source profile; the existing policy and execution path are unchanged. */
    public static RunResult runStrictStandaloneAtto(
            Path entryFile, IsolatePolicy policy, RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode, ExecutionProfile executionProfile,
            Set<String> allowedHostClasses, Map<String, String> environment,
            InputStream input, OutputStream out, OutputStream err) throws IOException {
        if (input != null) policy.require(IsolatePolicy.Capability.STDIN, "host stdin admission");
        return runWithExitStatusInternal(entryFile, policy, permissions, permissionCheckMode,
                executionProfile, allowedHostClasses, environment, out, err, null, input, true);
    }

    /** Explicit guest argv, separate from the host's policy/application arguments. */
    public static RunResult runWithGuestArguments(
            Path entryFile, IsolatePolicy policy, RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode, ExecutionProfile executionProfile,
            Set<String> allowedHostClasses, Map<String, String> environment,
            InputStream input, OutputStream out, OutputStream err, boolean strictStandaloneAtto,
            List<String> guestArguments) throws IOException {
        if (input != null) policy.require(IsolatePolicy.Capability.STDIN, "host stdin admission");
        return runWithExitStatusInternal(entryFile, policy, permissions, permissionCheckMode,
                executionProfile, allowedHostClasses, environment, out, err, null, input,
                strictStandaloneAtto, List.copyOf(guestArguments));
    }

    private static RunResult runWithExitStatusInternal(
            Path entryFile, IsolatePolicy policy, RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode, ExecutionProfile executionProfile,
            Set<String> allowedHostClasses, Map<String, String> environment, OutputStream out,
            OutputStream err, WorkflowHostServiceRegistry.Service trustedWorkflowService,
            InputStream input, boolean strictStandaloneAtto) throws IOException {
        return runWithExitStatusInternal(entryFile, policy, permissions, permissionCheckMode,
                executionProfile, allowedHostClasses, environment, out, err, trustedWorkflowService,
                input, strictStandaloneAtto, List.of());
    }

    private static RunResult runWithExitStatusInternal(
            Path entryFile,
            IsolatePolicy policy,
            RuntimePermissions permissions,
            PermissionCheckMode permissionCheckMode,
            ExecutionProfile executionProfile,
            Set<String> allowedHostClasses,
            Map<String, String> environment,
            OutputStream out,
            OutputStream err,
            WorkflowHostServiceRegistry.Service trustedWorkflowService,
            InputStream input, boolean strictStandaloneAtto, List<String> guestArguments) throws IOException {
        Path entry = entryFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(entry)) throw new IllegalArgumentException("not a file: " + entry);

        LinkedHashMap<String, MixedSourceUnit> units = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, String>> importResolutions = new LinkedHashMap<>();
        // The v2 legacy manifest is an explicit closed scalar namespace
        // profile. Use the same compiler and policy-controlled runner below.
        if (strictStandaloneAtto) PinnedNamespaceFilePlan.rejectForStrictStandalone(entryFile);
        PackageLayout pinnedLayout = strictStandaloneAtto ? null
                : PinnedNamespaceFilePlan.loadIfPresent(entryFile, units, importResolutions);
        if (pinnedLayout == null) {
            OresProjectConfig projectConfig = OresProjectConfig.discover(entry, environment);
            projectConfig.requireStdJavaBackend();
            if (strictStandaloneAtto) collectStrictStandaloneAtto(entry, units);
            else {
                PackageGraph packages = PackageGraph.load(projectConfig);
                printWarnings(packages, err);
                collectImportClosure(entry, units, projectConfig, packages,
                        packages == null ? null : packages.root(), importResolutions,
                        new SourceAdmissionBudget(), 0);
            }
        }
        ensureJavaEntryContainsOres(entry, units);
        boolean hasJavaSource = units.values().stream().anyMatch(MixedSourceUnit::hasJavaSource);
        if (hasJavaSource) {
            policy.require(IsolatePolicy.Capability.JAVA_SOURCE_INTEROP, "mixed Java/Ores source islands");
            policy.require(IsolatePolicy.Capability.JAVA_INTEROP, "mixed Java/Ores object interop");
            if (policy.adversarial()) throw new SecurityException("mixed Java/Ores source islands are disabled for adversarial isolates");
            if (executionProfile.mode() != ExecutionProfile.Mode.JIT) {
                throw new IllegalArgumentException("java { ... } / ores { ... } source islands currently require --mode=jit; AOT/hybrid builds must precompile Java source");
            }
        }

        Map<String, String> sources = oresSources(units);
        IncrementalCompiler compiler = new IncrementalCompiler();
        PackageLayout layout = pinnedLayout == null ? PackageLayout.NONE : pinnedLayout;
        IncrementalCompiler.BuildResult build = executionProfile.guestJitAllowed()
                && permitsLinkedBufferedStdio(entry, units, policy)
                ? IncrementalCompiler.compileLinkedSuspendingStdio(
                        sources, importResolutions, strictStandaloneAtto, layout, unitId(entry))
                : strictStandaloneAtto
                        ? compiler.compileStrictAtto(sources, importResolutions, layout)
                        : compiler.compile(sources, importResolutions, layout);
        Map<String, Ast.Program> programs = parseJavaFacades(units, strictStandaloneAtto);
        Map<String, CheckedLinkedImportAdmission> checkedAdmissions = new LinkedHashMap<>();
        for (var unit : build.units().values()) {
            var admission = CheckedLinkedImportAdmission.forUnit(unit, build, units, importResolutions);
            if (admission != null) checkedAdmissions.put(unit.unitId(), admission);
        }
        int exitStatus = 0;
        String entryId = unitId(entry);
        MixedSourceUnit entryUnit = units.get(entryId);
        if (entryUnit == null) throw new IllegalStateException("entry source unit was not collected: " + entryId);

        try (MixedJavaCompiler.Compilation javaCompilation = MixedJavaCompiler.compile(new ArrayList<>(units.values()), programs)) {
            LinkedHashSet<String> effectiveHostClasses = new LinkedHashSet<>(allowedHostClasses);
            effectiveHostClasses.addAll(javaCompilation.hostClasses());

            Thread currentThread = Thread.currentThread();
            ClassLoader previousLoader = currentThread.getContextClassLoader();
            currentThread.setContextClassLoader(javaCompilation.classLoader());
            try {
                Context.Builder builder = policy.restrictedContextBuilder(
                        executionProfile,
                        effectiveHostClasses,
                        permissions,
                        permissionCheckMode);
                // EnvironmentAccess.NONE stays set by the isolate policy.
                // Bind only a bounded, authorized subset of the explicit host
                // map, never inherit the JVM's ambient process environment.
                builder.environment(admittedGuestEnvironment(policy, permissions, environment));
                if (out != null) builder.out(forwardingStream(out));
                if (err != null) {
                    builder.err(forwardingStream(err));
                    // Engine diagnostics are host messages, not guest stderr.
                    // Preserve them on the host's non-closing diagnostic stream
                    // for the developer profile. Do not broaden adversarial
                    // output authority or suppress interpreter-fallback warnings.
                    if (!policy.adversarial()) builder.logHandler(forwardingStream(System.err));
                }
                if (input != null) builder.in(new FilterInputStream(input) {
                    @Override public void close() { /* host retains ownership */ }
                });

                try (ProgramStop.Running running = ProgramStop.enter();
                     GuestProcessArguments.Scope guestScope = guestArguments.isEmpty()
                            ? () -> {} : GuestProcessArguments.provision(guestArguments);
                     Context context = builder.build()) {
                    // Provision only the intended Oreslang context, before any
                    // user source is parsed/initialized. A scoped one-shot
                    // ThreadLocal must never surround mixed-source compilation.
                    if (trustedWorkflowService != null) {
                        try (WorkflowHostServiceRegistry.ProvisioningScope ignored =
                                     WorkflowHostServiceRegistry.provisionForHost(trustedWorkflowService)) {
                            context.initialize(OresLanguage.ID);
                        }
                    } else if (!guestArguments.isEmpty()) {
                        // Consume the one-shot snapshot in exactly this context
                        // before any linked unit or child actor is initialized.
                        context.initialize(OresLanguage.ID);
                    }
                    if (input != null) {
                        context.initialize(OresLanguage.ID);
                        context.enter();
                        try { OresContext.get(null).sourceStdin().bind(input); }
                        finally { context.leave(); }
                    }
                    LinkedHashMap<String, Value> parsedUnits = new LinkedHashMap<>();
                    List<String> ids = new ArrayList<>(build.units().keySet());
                    ids.sort(String::compareTo);

                    for (String id : ids) {
                        IncrementalCompiler.CompiledUnit unit = build.units().get(id);
                        CheckedLinkedImportAdmission admission = checkedAdmissions.get(id);
                        dev.oreslang.compiler.AttoCoverageV1.prepare(unit.program(), unit.sourceText());
                        Source source = Source.newBuilder(OresLanguage.ID, unit.sourceText(), id)
                                .mimeType(OresLanguage.MIME_TYPE)
                                .cached(admission == null && unit.bufferedStdioProof() == null)
                                .buildLiteral();
                        try (OresLanguage.PrecheckedProgramScope ignored = admission != null
                                ? OresLanguage.openCheckedLinkedProgram(admission)
                                : unit.bufferedStdioProof() != null
                                    ? OresLanguage.openLinkedBufferedStdioProgram(unit)
                                    : OresLanguage.openPrecheckedProgram(id, unit.sourceText(), unit.program())) {
                            parsedUnits.put(id, context.parse(source));
                        }
                    }

                    for (Map.Entry<String, Map<String, String>> importer : importResolutions.entrySet()) {
                        Value parsed = parsedUnits.get(importer.getKey());
                        if (parsed == null) continue;
                        for (Map.Entry<String, String> resolution : importer.getValue().entrySet()) {
                            parsed.execute(
                                    OresEvalRootNode.REGISTER_IMPORT_COMMAND,
                                    resolution.getKey(),
                                    resolution.getValue());
                        }
                    }

                    for (String id : ids) parsedUnits.get(id).execute(OresEvalRootNode.LINK_ONLY_COMMAND);
                    for (List<String> group : build.initializationGroups()) {
                        for (String id : group) parsedUnits.get(id).execute(OresEvalRootNode.INIT_ONLY_COMMAND);
                    }

                    LinkedHashMap<String, MixedInteropBridge.Invoker> bridgeInvokers = new LinkedHashMap<>();
                    for (Map.Entry<String, Value> parsed : parsedUnits.entrySet()) {
                        Value unit = parsed.getValue();
                        bridgeInvokers.put(parsed.getKey(), (function, arguments) -> {
                            Object[] invocation = new Object[2 + arguments.length];
                            invocation[0] = OresEvalRootNode.INVOKE_PUBLIC_COMMAND;
                            invocation[1] = function;
                            System.arraycopy(arguments, 0, invocation, 2, arguments.length);
                            return toHostValue(unit.execute(invocation));
                        });
                    }

                    try (MixedInteropBridge.Scope ignored = MixedInteropBridge.open(bridgeInvokers)) {
                        if (entryUnit.primaryLanguage() == MixedSourceUnit.PrimaryLanguage.JAVA) {
                            invokeJavaMain(javaCompilation.classLoader(), javaCompilation.mainClass(entryId));
                        } else {
                            Value entryPoint = parsedUnits.get(entryId);
                            if (entryPoint == null) throw new IllegalStateException("entry unit was not linked: " + entryId);
                            OresContext program;
                            context.enter();
                            try { program = OresContext.get(null); }
                            finally { context.leave(); }
                            running.stopWith(program::stopProgram);
                            Value mainResult;
                            try {
                                mainResult = entryPoint.execute(OresEvalRootNode.MAIN_ONLY_COMMAND);
                            } catch (RuntimeException failure) {
                                try {
                                    entryPoint.execute(OresEvalRootNode.FAILED_EXIT_COMMAND);
                                } catch (RuntimeException cleanup) {
                                    failure.addSuppressed(cleanup);
                                }
                                program.writeOutput();
                                running.cleaned();
                                throw failure;
                            }
                            exitStatus = requireExitStatus(mainResult);
                            boolean workerFailure = entryPoint.execute(OresEvalRootNode.LINKED_EXIT_COMMAND).asBoolean();
                            if (workerFailure && exitStatus == 0) exitStatus = 2;
                            program.writeOutput();
                            running.cleaned();
                        }
                    }
                }
            } finally {
                currentThread.setContextClassLoader(previousLoader);
            }
        }
        return new RunResult(build, exitStatus);
    }

    private static boolean permitsLinkedBufferedStdio(Path entry,
            Map<String, MixedSourceUnit> units, IsolatePolicy policy) {
        // The verified SourceTask path owns the parking continuation; do not
        // extend this authority to foreign source islands or adversarial contexts.
        return entry.toString().endsWith(".atto")
                && (policy == null || !policy.adversarial())
                && units.values().stream().noneMatch(unit -> unit.hasJavaSource()
                    || !unit.foreignIslands().isEmpty());
    }

    private static int requireExitStatus(Value value) {
        if (value == null || value.isNull()) return 0;
        if (!value.fitsInInt()) {
            throw new IllegalArgumentException("Oreslang main() exit status must be an int");
        }
        int code = value.asInt();
        if (code < 0 || code > 255) {
            throw new IllegalArgumentException("Oreslang process exit status must be in 0..255: " + code);
        }
        return code;
    }

    /** The embedder's error stream, and the host process's only when none was given. */
    private static void printWarnings(PackageGraph packages, OutputStream err) {
        if (packages == null) return;
        PrintStream warnings = err == null ? System.err
                : new PrintStream(forwardingStream(err), true, StandardCharsets.UTF_8);
        packages.warnings().forEach(warnings::println);
    }

    /**
     * Graal's UNTRUSTED sandbox rejects raw System.out/System.err as ambient
     * standard streams. Always present host-selected output as an explicit,
     * non-closing redirection while preserving the caller-owned destination.
     */
    private static OutputStream forwardingStream(OutputStream target) {
        return new OutputStream() {
            @Override public void write(int value) throws IOException {
                target.write(value);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                target.write(bytes, offset, length);
            }

            @Override public void flush() throws IOException {
                target.flush();
            }

            @Override public void close() throws IOException {
                // The embedding caller owns the underlying stream (often
                // System.out/System.err); Context.close must not close it.
                target.flush();
            }
        };
    }

    private static Object toHostValue(Value value) {
        if (value == null || value.isNull()) return null;
        if (value.isHostObject()) return value.asHostObject();
        if (value.isBoolean()) return value.asBoolean();
        if (value.isString()) return value.asString();
        if (value.fitsInInt()) return value.asInt();
        if (value.fitsInLong()) return value.asLong();
        if (value.fitsInDouble()) return value.asDouble();
        return value;
    }

    private static void invokeJavaMain(ClassLoader loader, String className) {
        if (className == null || className.isBlank()) throw new IllegalStateException("mixed Java entry has no main class");
        try {
            Class<?> type = Class.forName(className, true, loader);
            Method main = type.getMethod("main", String[].class);
            if (!Modifier.isStatic(main.getModifiers()) || main.getReturnType() != void.class) {
                throw new IllegalArgumentException("Java entry main must be public static void main(String[]): " + className);
            }
            main.invoke(null, (Object) new String[0]);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Java mixed-source main failed", cause);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalArgumentException("cannot invoke Java mixed-source main on " + className, failure);
        }
    }

    private static void ensureJavaEntryContainsOres(Path entry, Map<String, MixedSourceUnit> units) {
        MixedSourceUnit unit = units.get(unitId(entry));
        if (unit != null && unit.primaryLanguage() == MixedSourceUnit.PrimaryLanguage.JAVA && unit.foreignIslands().isEmpty()) {
            throw new IllegalArgumentException("a .java Oreslang entry must contain at least one ores { ... } island");
        }
    }

    // IncrementalCompiler has already checked the entire graph. MixedJavaCompiler
    // needs a raw AST only for a unit that generates a Java-to-Atto facade.
    // Policy checks and static import validation still inspect every source.
    static Map<String, Ast.Program> parseJavaFacades(
            Map<String, MixedSourceUnit> units, boolean strictStandaloneAtto) {
        Map<String, String> mixed = new LinkedHashMap<>();
        for (MixedSourceUnit unit : units.values()) {
            if (unit.hasJavaSource() && unit.hasOresSource()) {
                mixed.put(unit.unitId(), unit.oresSource());
            }
        }
        return mixed.isEmpty() ? Map.of() : parsePrograms(mixed, strictStandaloneAtto);
    }

    private static Map<String, Ast.Program> parsePrograms(Map<String, String> sources, boolean strictStandaloneAtto) {
        LinkedHashMap<String, Ast.Program> programs = new LinkedHashMap<>();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            programs.put(source.getKey(), strictStandaloneAtto
                    ? Parser.parseStrictAtto(source.getValue()) : Parser.parseSourceUnit(source.getValue(), source.getKey()));
        }
        return programs;
    }

    private static Map<String, String> oresSources(Map<String, MixedSourceUnit> units) {
        LinkedHashMap<String, String> sources = new LinkedHashMap<>();
        for (MixedSourceUnit unit : units.values()) if (unit.hasOresSource()) sources.put(unit.unitId(), unit.oresSource());
        return sources;
    }

    // No implicit fallback, no foreign islands or import resolution in this initial profile.
    private static void collectStrictStandaloneAtto(Path entry, Map<String, MixedSourceUnit> units)
            throws IOException {
        if (!entry.getFileName().toString().endsWith(".atto") || Files.isSymbolicLink(entry)) {
            throw new IllegalArgumentException("ATTO_STRICT_STANDALONE: requires a non-symlink .atto file");
        }
        BoundedSourceReader.ReadResult source = BoundedSourceReader.readWithByteCount(entry);
        SourceAdmissionBudget budget = new SourceAdmissionBudget();
        budget.checkCanAdmitUnit(0);
        budget.admit(source.byteCount(), 0);
        MixedSourceUnit mixed = MixedSourceUnit.parse(entry, source.text());
        if (mixed.hasJavaSource() || !mixed.hasOresSource() || !mixed.foreignIslands().isEmpty()) {
            throw new IllegalArgumentException("ATTO_STRICT_STANDALONE: foreign or empty source is unsupported");
        }
        Ast.Program parsed = Parser.parseStrictAtto(mixed.oresSource());
        if (!parsed.imports().isEmpty()) {
            throw new IllegalArgumentException("ATTO_STRICT_STANDALONE: imports require strict linked-graph qualification");
        }
        units.put(unitId(entry), mixed);
    }

    private static void collectImportClosure(
            Path unit,
            Map<String, MixedSourceUnit> units,
            OresProjectConfig projectConfig,
            PackageGraph packages,
            PackageGraph.Node owner,
            Map<String, Map<String, String>> importResolutions,
            SourceAdmissionBudget budget,
            int depth) throws IOException {
        Path normalized = unit.toAbsolutePath().normalize();
        // Do not admit an Atto source-file symlink alias as a trusted
        // entrypoint or transitive import; read the reviewed path directly.
        if (normalized.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".atto")
                && Files.isSymbolicLink(normalized)) {
            throw new SecurityException("symlinked .atto source is not allowed: " + normalized);
        }
        String id = unitId(normalized);
        if (units.containsKey(id)) return;
        // Fail before any file I/O or parsing when import recursion is too deep.
        budget.checkCanAdmitUnit(depth);

        BoundedSourceReader.ReadResult source = BoundedSourceReader.readWithByteCount(normalized);
        budget.admit(source.byteCount(), depth);
        if (packages != null && owner != packages.root()) owner.requireVerified(normalized, source.text());
        MixedSourceUnit mixed = MixedSourceUnit.parse(normalized, source.text());
        units.put(id, mixed);
        if (!mixed.hasOresSource()) return;

        final Ast.Program program;
        try {
            program = Parser.parseSourceUnit(mixed.oresSource(), id);
        } catch (IllegalArgumentException malformedSource) {
            throw new SourceUnitDiagnosticException(id, "", "", malformedSource);
        }
        for (Ast.ImportDecl imported : program.imports()) {
            ImportRules.validate(imported);
            if (ImportRules.isJavaPath(imported.path())) continue;

            if (CoreLibrarySources.isLayeredLibraryImport(imported.path())) {
                CoreLibrarySources.LibraryUnit library =
                        CoreLibrarySources.libraryUnit(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), library.unitId());
                collectLayeredLibraryClosure(library, units, importResolutions,
                        budget, depth + 1);
                continue;
            }

            if (CoreLibrarySources.isStdImport(imported.path())) {
                String targetId = CoreLibrarySources.unitId(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), targetId);
                collectStdImportClosure(imported.path(), units, importResolutions,
                        budget, depth + 1);
                continue;
            }

            if (CoreLibrarySources.isOresCoreImport(imported.path())) {
                String targetId = CoreLibrarySources.oresCoreUnitId(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), targetId);
                collectOresCoreImportClosure(imported.path(), units, importResolutions,
                        budget, depth + 1);
                continue;
            }

            if (CoreLibrarySources.isReservedOresLibraryImport(imported.path())) {
                throw new IllegalArgumentException(
                        "reserved Oreslang library import must name a canonical module: "
                                + imported.path());
            }

            ImportRules.PackageSelector selector = ImportRules.packageSelector(imported.path());
            if (selector != null) {
                if (packages == null) {
                    throw new IllegalArgumentException("E_PACKAGE_UNDECLARED: importing '" + selector.source()
                            + "' needs a manifest, such as .atto.toml or " + OresProjectConfig.ATTO_MANIFEST_NAME
                            + ", that lists it in [dependencies]");
                }
                PackageGraph.Selection selected = packages.select(owner, selector.source(), selector.namespace());
                recordImportResolution(importResolutions, id, imported.path(), unitId(selected.file()));
                collectImportClosure(selected.file(), units, selected.owner().config(), packages,
                        selected.owner(), importResolutions, budget, depth + 1);
                continue;
            }

            String raw = imported.path().replace('\\', '/');
            java.util.Optional<Path> target = projectConfig.resolveImport(normalized, imported.path());
            if (target.isEmpty()) {
                if (raw.startsWith(".") || Path.of(raw).isAbsolute()) {
                    throw new IllegalArgumentException(
                            "filesystem import '" + imported.path() + "' from '" + id + "' does not resolve to a file");
                }
                // Preserve the existing package-resolver boundary for bare
                // imports that are not present in project/ORESLANG_PATH roots.
                continue;
            }

            Path resolvedTarget = target.get().toAbsolutePath().normalize();
            if (Files.isSameFile(normalized, resolvedTarget)) {
                throw new IllegalArgumentException(
                        "source unit '" + id + "' cannot import itself via '" + imported.path() + "'");
            }

            String targetId = unitId(resolvedTarget);
            recordImportResolution(importResolutions, id, imported.path(), targetId);
            collectImportClosure(resolvedTarget, units, projectConfig, packages, owner, importResolutions,
                    budget, depth + 1);
        }
    }


    /**
     * Collects a layered core/alloc/std v1 unit and its library-only closure.
     * A unit may import only compiler-owned units of its own or a lower layer.
     */
    private static void collectLayeredLibraryClosure(
            CoreLibrarySources.LibraryUnit library,
            Map<String, MixedSourceUnit> units,
            Map<String, Map<String, String>> importResolutions,
            SourceAdmissionBudget budget,
            int depth) throws IOException {
        String id = library.unitId();
        if (units.containsKey(id)) return;
        budget.checkCanAdmitUnit(depth);
        String source = CoreLibrarySources.linkedLibrarySource(library);
        budget.admit(source.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, depth);
        MixedSourceUnit mixed = MixedSourceUnit.parse(id, library.fileName(), source);
        if (mixed.hasJavaSource()) {
            throw new SecurityException(
                    "compiler-owned library units must be native Atto: " + id);
        }
        Ast.Program program = Parser.parse(mixed.oresSource());
        java.util.List<CoreLibrarySources.LibraryUnit> dependencies = new java.util.ArrayList<>();
        java.util.List<String> olderStdModules = new java.util.ArrayList<>();
        for (Ast.ImportDecl imported : program.imports()) {
            ImportRules.validate(imported);
            // Some std modules, such as atto.std/time, are still in the older registry.
            if (library.layer() == CoreLibrarySources.Layer.STD
                    && CoreLibrarySources.isCompilerOwnedAttoStdModule(imported.path())) {
                olderStdModules.add(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), CoreLibrarySources.unitId(imported.path()));
                continue;
            }
            if (!CoreLibrarySources.isLayeredLibraryImport(imported.path())) {
                throw new IllegalArgumentException("compiler-owned atto."
                        + library.layer().label() + " modules may import only atto.core/*, atto.alloc/* or atto.std/*: "
                        + id + " -> " + imported.path());
            }
            CoreLibrarySources.LibraryUnit dependency =
                    CoreLibrarySources.libraryUnit(imported.path());
            if (!CoreLibrarySources.layerMayDependOn(library.layer(), dependency.layer())) {
                throw new IllegalArgumentException("compiler-owned atto."
                        + library.layer().label() + " modules may not depend on atto."
                        + dependency.layer().label() + "/*: " + id + " -> " + imported.path());
            }
            dependencies.add(dependency);
            recordImportResolution(importResolutions, id, imported.path(), dependency.unitId());
        }
        units.put(id, mixed);
        for (CoreLibrarySources.LibraryUnit dependency : dependencies) {
            collectLayeredLibraryClosure(dependency, units, importResolutions, budget, depth + 1);
        }
        for (String path : olderStdModules) {
            collectStdImportClosure(path, units, importResolutions, budget, depth + 1);
        }
    }

    /**
     * Collects compiler-owned hosted source under ores.std/* (and the temporary
     * legacy std/* spelling). Hosted std may depend on ores.core or ores.std,
     * but never on application/ambient modules or Java source islands.
     */
    private static void collectStdImportClosure(
            String importPath,
            Map<String, MixedSourceUnit> units,
            Map<String, Map<String, String>> importResolutions,
            SourceAdmissionBudget budget,
            int depth) throws IOException {
        String id = CoreLibrarySources.unitId(importPath);
        if (units.containsKey(id)) return;
        budget.checkCanAdmitUnit(depth);

        String source = CoreLibrarySources.source(importPath);
        budget.admit(source.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, depth);
        MixedSourceUnit mixed = MixedSourceUnit.parse(
                id,
                CoreLibrarySources.fileName(importPath),
                source);
        if (mixed.hasJavaSource()) {
            throw new SecurityException(
                    "packaged ores.std modules must be native Oreslang, not Java source islands: "
                            + importPath);
        }

        Ast.Program program = Parser.parse(mixed.oresSource());
        for (Ast.ImportDecl imported : program.imports()) {
            ImportRules.validate(imported);
            if (ImportRules.isJavaPath(imported.path())) {
                throw new SecurityException(
                        "ores.std cannot import Java host classes: "
                                + importPath + " -> " + imported.path());
            }
            if (CoreLibrarySources.isStdImport(imported.path())) {
                CoreLibrarySources.unitId(imported.path());
                continue;
            }
            if (CoreLibrarySources.isOresCoreImport(imported.path())) {
                CoreLibrarySources.oresCoreUnitId(imported.path());
                continue;
            }
            throw new IllegalArgumentException(
                    "ores.std cannot import project or ambient modules: "
                            + importPath + " -> " + imported.path());
        }

        units.put(id, mixed);
        for (Ast.ImportDecl imported : program.imports()) {
            if (CoreLibrarySources.isStdImport(imported.path())) {
                String targetId = CoreLibrarySources.unitId(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), targetId);
                collectStdImportClosure(imported.path(), units, importResolutions,
                        budget, depth + 1);
            } else {
                String targetId = CoreLibrarySources.oresCoreUnitId(imported.path());
                recordImportResolution(importResolutions, id, imported.path(), targetId);
                collectOresCoreImportClosure(imported.path(), units, importResolutions,
                        budget, depth + 1);
            }
        }
    }

    /**
     * Collects the closed ores.core registry. Core is strictly downward closed:
     * it may import only ores.core and cannot reach Java, ores.std, project
     * source, ORESLANG_PATH, filesystem, process, network or other host APIs
     * through module resolution.
     */
    private static void collectOresCoreImportClosure(
            String importPath,
            Map<String, MixedSourceUnit> units,
            Map<String, Map<String, String>> importResolutions,
            SourceAdmissionBudget budget,
            int depth) throws IOException {
        String id = CoreLibrarySources.oresCoreUnitId(importPath);
        if (units.containsKey(id)) return;
        budget.checkCanAdmitUnit(depth);

        String source = CoreLibrarySources.oresCoreSource(importPath);
        budget.admit(source.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, depth);
        MixedSourceUnit mixed = MixedSourceUnit.parse(
                id,
                CoreLibrarySources.oresCoreFileName(importPath),
                source);
        if (mixed.hasJavaSource()) {
            throw new SecurityException(
                    "packaged ores.core modules must be native Oreslang, not Java source islands: "
                            + importPath);
        }

        Ast.Program program = Parser.parse(mixed.oresSource());
        for (Ast.ImportDecl imported : program.imports()) {
            ImportRules.validate(imported);
            if (ImportRules.isJavaPath(imported.path())) {
                throw new SecurityException(
                        "ores.core cannot import Java host classes: "
                                + importPath + " -> " + imported.path());
            }
            if (!CoreLibrarySources.isOresCoreImport(imported.path())) {
                throw new IllegalArgumentException(
                        "ores.core cannot import ores.std, project, or ambient modules: "
                                + importPath + " -> " + imported.path());
            }
            CoreLibrarySources.oresCoreUnitId(imported.path());
        }

        units.put(id, mixed);
        for (Ast.ImportDecl imported : program.imports()) {
            String targetId = CoreLibrarySources.oresCoreUnitId(imported.path());
            recordImportResolution(importResolutions, id, imported.path(), targetId);
            collectOresCoreImportClosure(imported.path(), units, importResolutions,
                    budget, depth + 1);
        }
    }

    private static void recordImportResolution(
            Map<String, Map<String, String>> importResolutions,
            String importerId,
            String importPath,
            String targetId) {
        Map<String, String> importer = importResolutions.computeIfAbsent(
                importerId,
                ignored -> new LinkedHashMap<>());
        String previous = importer.putIfAbsent(importPath, targetId);
        if (previous != null && !previous.equals(targetId)) {
            throw new IllegalArgumentException(
                    "import '" + importPath + "' from '" + importerId
                            + "' resolved to both '" + previous + "' and '" + targetId + "'");
        }
    }

    public static String unitId(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }
}
