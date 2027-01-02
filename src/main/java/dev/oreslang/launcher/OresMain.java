package dev.oreslang.launcher;

import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.CompilerEffectAnalysisV0;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import dev.oreslang.compiler.ReachabilityReport;
import dev.oreslang.compiler.TreeShaker;
import dev.oreslang.ast.Ast;
import dev.oreslang.config.OresProjectConfig;
import dev.oreslang.parser.Parser;
import dev.oreslang.nodes.AttoActorStateManifestV1;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.NativeBuildMode;
import dev.oreslang.runtime.CorePerf;
import dev.oreslang.runtime.CoreDebug;
import dev.oreslang.runtime.CoreLog;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class OresMain {
    private static final Pattern POSITIONED_DIAGNOSTIC = Pattern.compile(
            "^Oreslang\\s+(?:lexer|parse)\\s+error\\s+at\\s+(\\d+):(\\d+):\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);

    private OresMain() { }

    /**
     * Only the standalone command-line host is permitted to terminate its process.
     * Embedders use LinkedProgramRunner.runWithExitStatus() instead.
     */
    public static void main(String[] args) {
        dev.oreslang.runtime.ProgramStop.onSignal();
        int status = exitStatusForArgs(args);
        if (status != 0) System.exit(status);
    }

    /** Testable CLI boundary: syntax/configuration failures never masquerade as success. */
    static int exitStatusForArgs(String[] args) {
        try {
            int status = runForExitStatus(args);
            // PrintStream records failed writes instead of throwing IOException.
            // Flush and inspect both CLI streams before publishing success.
            if (status == 0 && (System.out.checkError() || System.err.checkError())) {
                System.err.println("oreslang: failed to publish CLI output");
                return 1;
            }
            return status;
        } catch (UsageException failure) {
            System.err.println("oreslang: " + safeDiagnosticText(failure.getMessage()));
            return 2;
        } catch (Exception failure) {
            // The process already ends with the status of its signal.
            if (dev.oreslang.runtime.ProgramStop.requested()) return 1;
            if (Boolean.getBoolean("atto.debug.stack")) failure.printStackTrace();
            String message = failure.getMessage();
            System.err.println("oreslang: " + safeDiagnosticText(
                    message == null || message.isBlank()
                            ? failure.getClass().getSimpleName() : message));
            return 1;
        }
    }

    static String buildInfoJson() {
        return "{\"build_mode\":\"" + NativeBuildMode.kind().name().toLowerCase(Locale.ROOT)
                + "\",\"default_execution_mode\":\"" + NativeBuildMode.defaultExecutionMode()
                + "\",\"managed_reference_mode\":\""
                + NativeBuildMode.managedReferenceMode().name().toLowerCase(Locale.ROOT)
                + "\",\"guest_execution\":\"" + (NativeBuildMode.kind() == NativeBuildMode.Kind.AOT
                    ? "interpreter-no-jit" : "runtime-selected")
                + "\",\"full_guest_aot_proven\":" + NativeBuildMode.fullGuestAotProven()
                + ",\"zero_guest_tracing_gc_proven\":" + NativeBuildMode.zeroGuestTracingGcProven()
                + ",\"zero_process_gc_proven\":" + NativeBuildMode.zeroProcessGcProven()
                + "}";
    }

    private static int runForExitStatus(String[] args) throws Exception {
        final int pthreads;
        try {
            var taken = PthreadsOption.take(args);
            pthreads = taken.threads();
            args = taken.rest();
        } catch (IllegalArgumentException bad) {
            throw new UsageException(bad.getMessage());
        }
        if (args.length > 0 && "--machine-v1".equals(args[0])) return MachineV1.run(args);
        if (args.length > 0 && "--select-arms-v1".equals(args[0])) {
            int status = SelectArmsCliV1.run(args);
            if (status < 0) throw new UsageException(SelectArmsCliV1.USAGE);
            return status;
        }
        // Delegated build/test commands keep their own argument contracts.
        boolean delegated = args.length > 0 && Set.of("build", "test").contains(args[0]);
        int separator = delegated ? -1 : java.util.Arrays.asList(args).indexOf("--");
        List<String> guestArguments = separator < 0 ? List.of()
                : List.of(java.util.Arrays.copyOfRange(args, separator + 1, args.length));
        if (separator >= 0) {
            args = java.util.Arrays.copyOf(args, separator);
            if (!guestArguments.isEmpty() && (args.length > 0 && Set.of(
                    "--index-dependency-evidence-v1", "--index-cfg-v1", "--instrument-capabilities",
                    "--index-facts-v1", "--index-facts", "--durable-counter-actor-v1",
                    "--durable-scalar-codec-v1", "--verify=strict", "--build-info").contains(args[0])
                    || java.util.Arrays.asList(args).contains("--venv-compiler-facts-v1")
                    || java.util.Arrays.asList(args).contains("--static-safety")))
                throw new UsageException("guest arguments require ordinary source execution");
        }
        if (java.util.Arrays.asList(args).contains("--venv-compiler-facts-v1")) {
            if (args.length != 1) throw new UsageException("--venv-compiler-facts-v1 must be used alone");
            // JVM properties are diagnostic hints, not authenticated hardware facts.
            String arch = switch (System.getProperty("os.arch", "")) {
                case "amd64", "x86_64" -> "x86_64";
                case "aarch64", "arm64" -> "aarch64";
                case "x86", "i386" -> "x86";
                default -> "unknown";
            };
            String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String os = osName.equals("linux") ? "linux" : osName.startsWith("windows") ? "windows" :
                    osName.equals("mac os x") ? "macos" : "unknown";
            String version = OresMain.class.getPackage().getImplementationVersion();
            if (version == null || !version.matches("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}"))
                version = "unverified";
            String report = "atto-compiler-facts-v1\nbackend=java\nversion=" + version
                    + "\ncompiler_host_arch=" + arch + "\ncompiler_host_os=" + os
                    + "\noutput_family=java-truffle-host\nsource_commit=unverified\nartifact_sha256=unverified\nruntime_abi=unverified\nmemory_abi=unverified\nmemory_enforcement=unverified\nguest_aot=unverified\nguest_zero_gc=unverified\ncompiler_execution=not-authorized\n";
            System.out.writeBytes(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
            return System.out.checkError() ? 1 : 0;
        }
        if (args.length > 0 && args[0].equals("--index-dependency-evidence-v1")) {
            if (args.length != 3 || !args[1].endsWith(".atto"))
                throw new UsageException("usage: --index-dependency-evidence-v1 source.atto logical/unit/path");
            if (!dev.oreslang.compiler.AttoIndexFactsV1.validUnitPath(args[2]))
                throw new UsageException("E_INDEX_UNIT_ID: expected canonical workspace-relative unit path");
            Path input = Path.of(args[1]);
            if (!Files.isRegularFile(input, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("dependency evidence requires a regular .atto source");
            final String bundle;
            try {
                bundle = dev.oreslang.compiler.AttoIndexFactsV1.emitDependencyEvidence(readBoundedOresSource(input), args[2], "java-checked-v1");
            } catch (IllegalArgumentException e) {
                System.err.println(e.getMessage());
                return 1;
            }
            System.out.writeBytes(bundle.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
            return System.out.checkError() ? 1 : 0;
        }
        if (args.length > 0 && args[0].equals("--index-cfg-v1")) {
            if (args.length != 3 || args[1].startsWith("-") || !args[1].endsWith(".atto"))
                throw new UsageException("usage: --index-cfg-v1 source.atto logical/unit/path.atto");
            Path input = Path.of(args[1]);
            if (!Files.isRegularFile(input, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("index CFG requires a regular .atto source");
            String cfg = dev.oreslang.compiler.AttoIndexCfgV1.emit(readBoundedOresSource(input), args[2]);
            System.out.writeBytes((cfg + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
            return System.out.checkError() ? 1 : 0;
        }
        if (args.length > 0 && args[0].equals("--instrument-capabilities")) {
            if (args.length != 1) throw new UsageException("usage: --instrument-capabilities");
            String manifest = dev.oreslang.compiler.AttoToolHooksCapabilitiesV1.manifest("java-checked-v1");
            System.out.writeBytes(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
            return System.out.checkError() ? 1 : 0;
        }
        if (args.length > 0 && args[0].equals("--index-facts-v1")) {
            if (args.length != 3 || !args[1].endsWith(".atto"))
                throw new UsageException("usage: --index-facts-v1 source.atto logical/unit/path.atto");
            if (!dev.oreslang.compiler.AttoIndexFactsV1.validUnitPath(args[2]))
                throw new UsageException("E_INDEX_UNIT_ID: expected canonical workspace-relative unit path");
            Path input = Path.of(args[1]);
            if (!Files.isRegularFile(input, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("index facts require a regular .atto source");
            var emission = dev.oreslang.compiler.AttoIndexFactsV1.emitResult(readBoundedOresSource(input), args[2], "java-checked-v1");
            System.out.writeBytes(emission.facts().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
            return System.out.checkError() ? 1 : emission.exitStatus();
        }
        if (args.length > 0 && args[0].equals("--index-facts")) {
            if (args.length != 3 || !args[1].endsWith(".atto"))
                throw new UsageException("usage: --index-facts source.atto workspace-unit-key");
            Path input = Path.of(args[1]);
            if (!Files.isRegularFile(input, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("index facts require a regular .atto source");
            System.out.println(dev.oreslang.compiler.AttoIndexFactsV0.emit(readBoundedOresSource(input), args[2]));
            return 0;
        }
        if (args.length > 0 && (args[0].equals("--durable-counter-actor-v1") || args[0].equals("--durable-scalar-codec-v1"))) {
            boolean scalarCodec=args[0].equals("--durable-scalar-codec-v1");
            String className=scalarCodec?"AttoDurableScalarV1.java":"AttoDurableCounterV1.java";
            if(args.length!=4||!args[2].equals("-o")||!args[1].endsWith(".atto")||
               !Path.of(args[3]).getFileName().toString().equals(className))
                throw new UsageException("usage: "+args[0]+" input.atto -o "+className);
            Path input=Path.of(args[1]),output=Path.of(args[3]).toAbsolutePath();
            if(!Files.isRegularFile(input,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("durable counter requires regular source");
            if(Files.exists(output,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("durable counter requires fresh output");
            byte[] bytes;
            try(var stream=Files.newInputStream(input,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                bytes=stream.readNBytes(16385);
            }
            if(bytes.length>16384)throw new UsageException("durable counter source exceeds limit");
            String source=java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            String generated=scalarCodec?dev.oreslang.compiler.DurableScalarSourceV1.emitJava(source):dev.oreslang.compiler.DurableCounterSourceV1.emitJava(source);
            // Fresh trusted output directory. Never replace an existing artifact.
            Path temp=Files.createTempFile(output.getParent(),".atto-durable-",".tmp");
            try {
                Files.writeString(temp,generated,java.nio.charset.StandardCharsets.UTF_8);
                Files.move(temp,output);
            } finally {Files.deleteIfExists(temp);}
            return 0;
        }
        if (args.length > 0 && args[0].equals("--event-sourced-actor-v1")) {
            if (args.length != 4 || !args[2].equals("-o") || !args[1].endsWith(".atto"))
                throw new UsageException("usage: --event-sourced-actor-v1 input.atto -o DIRECTORY");
            Path input = Path.of(args[1]), output = Path.of(args[3]).toAbsolutePath();
            if (!Files.isRegularFile(input, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("an event-sourced actor requires a regular .atto source");
            if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new UsageException("an event-sourced actor requires a new output directory");
            System.out.println(dev.oreslang.compiler.EventSourcedActorSourceV1.compile(
                readBoundedOresSource(input), output));
            return 0;
        }
        if (args.length > 0 && args[0].equals("--verify=strict")) {
            boolean onlyCheck = args.length == 3 && args[1].equals("--check");
            boolean printValue = args.length == 3 && args[1].equals("--print-i64");
            if (!(args.length == 2 || onlyCheck || printValue))
                throw new UsageException("--verify=strict [--check|--print-i64] source.atto");
            Path path = Path.of(args[args.length - 1]);
            if (!isGuestSourceFile(path.toString()))
                throw new UsageException("--verify=strict requires an Atto source file");
            String source = readBoundedOresSource(path);
            Ast.Program checked = OresCompiler.analyze(Parser.parseVerifiedStrictI64(source));
            if (onlyCheck) return 0;
            // Bind the checked AST to the exact immutable source snapshot.
            // Never read the file a second time or invoke the ordinary parser.
            String id = "strict-verified.atto";
            var unit = org.graalvm.polyglot.Source.newBuilder(dev.oreslang.OresLanguage.ID, source, id)
                .mimeType(dev.oreslang.OresLanguage.MIME_TYPE).buildLiteral();
            try (var context = IsolatePolicy.developer().restrictedContextBuilder().build()) {
                org.graalvm.polyglot.Value guest;
                try (var scope = dev.oreslang.OresLanguage.openPrecheckedProgram(id, source, checked)) {
                    guest = context.parse(unit);
                }
                guest.execute(dev.oreslang.nodes.OresEvalRootNode.LINK_ONLY_COMMAND);
                guest.execute(dev.oreslang.nodes.OresEvalRootNode.INIT_ONLY_COMMAND);
                var value = guest.execute(dev.oreslang.nodes.OresEvalRootNode.MAIN_ONLY_COMMAND);
                if (printValue) {
                    if (!value.fitsInLong())
                        throw new IllegalArgumentException("strict main must return signed i64");
                    System.out.println(value.asLong());
                    return 0;
                }
                if (!value.fitsInInt() || value.asInt() < 0 || value.asInt() > 255)
                    throw new IllegalArgumentException("strict main exit status must be in 0..255");
                return value.asInt();
            }
        }
        if (args.length > 0 && args[0].equals("test")) {
            return ConcurrencyTestCommand.run(java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        // Explicit on-device AOT build paths. Never interpret "build" as a source file.
        // List profiles are opt-in. Preserve the existing LLVM build for all other inputs.
        if (args.length > 0 && args[0].equals("build")) {
            if (ListBuildCommand.handles(args))
                return ListBuildCommand.run(args, pthreads);
            return DeviceBuildCommand.run(args);
        }
        // Advisory compiler-source inspection never executes guest code and
        // cannot be combined with runtime/capability/isolate flags. Keeping
        // this in a closed, early argument branch prevents build profiles
        // from accidentally treating an AST warning scan as safety proof.
        if (java.util.Arrays.asList(args).contains("--static-safety"))
            return runStaticSafety(args);
        if (args.length == 1 && args[0].equals("--build-info")) {
            System.out.println(buildInfoJson());
            return 0;
        }
        String perfEnv = System.getenv("ORES_CORE_PERF");
        boolean corePerf = "true".equalsIgnoreCase(perfEnv) || "1".equals(perfEnv);
        String coreLogLevel = System.getenv().getOrDefault("ORES_CORE_LOG_LEVEL", "off");
        String debugEnv = System.getenv("ORES_CORE_DEBUG");
        boolean coreDebug = "true".equalsIgnoreCase(debugEnv) || "1".equals(debugEnv);
        String controlWorkers = System.getenv("ORES_CONTROL_WORKERS");
        String actorCarriersMax = System.getenv("ORES_ACTOR_CARRIERS_MAX");
        String isolatedActors = null;
        String threads = null;
        boolean strict = false;
        boolean strictStandaloneAtto = false;
        boolean qualifyClosedBufferedStdio = false;
        boolean checkOnly = false;
        boolean analyzeOnly = false;
        boolean buildAnalysis = false;
        boolean requireFullGuestAot = false;
        boolean requireZeroGuestTracingGc = false;
        String reachabilityReportPath = null;
        String actorStateManifestPath = null;
        String upgradeFromPath = null;
        List<Path> journals = new ArrayList<>();
        String actorControl = null, coverageMap = null, coverageRun = null, coverageUnit = null, coverageTest = null;
        List<String> buildDefines = new ArrayList<>();
        Set<String> buildEntryPoints = new LinkedHashSet<>();
        String mode = NativeBuildMode.defaultExecutionMode();
        String platform = "server";
        PermissionCheckMode permissionCheckMode = PermissionCheckMode.RUNTIME;
        RuntimePermissions.Builder permissionBuilder = new RuntimePermissions.Builder();
        EnumSet<RuntimePermissions.Permission> touchedPermissions =
                EnumSet.noneOf(RuntimePermissions.Permission.class);
        List<IsolatePolicy.Capability> additionalCapabilities = new ArrayList<>();
        Set<String> allowedHostClasses = new LinkedHashSet<>();
        String filename = null;

        for (int argIndex = 0; argIndex < args.length; argIndex++) {
            String arg = args[argIndex];
            try {
                // The native CLI probe supplies scoped paths as two tokens.
                // Preserve the legacy bare --allow-read grant when no scope
                // follows (including a source file that still needs selecting).
                if (arg.equals("--journal")) {
                    if (argIndex + 1 == args.length || args[argIndex + 1].isEmpty() || args[argIndex + 1].startsWith("-"))
                        throw new UsageException("--journal needs the path of one file");
                    journals.add(Path.of(args[++argIndex]));
                } else if (separator >= 0 && arg.equals("--allow-read") && argIndex + 1 < args.length
                        && !args[argIndex + 1].startsWith("-")
                        && (filename != null || !isGuestSourceFile(args[argIndex + 1])
                            && !args[argIndex + 1].endsWith(".java"))) {
                    permissionBuilder.allow(RuntimePermissions.Permission.READ, args[++argIndex]);
                    touchedPermissions.add(RuntimePermissions.Permission.READ);
                } else if (arg.equals("--strict-isolate")) strict = true;
                else if (arg.equals("--strict-atto-standalone")) strictStandaloneAtto = true;
                else if (arg.equals("--qualify-closed-buffered-stdio-v1")) qualifyClosedBufferedStdio = true;
                else if (arg.equals("--check")) checkOnly = true;
                else if (arg.equals("--analyze")) analyzeOnly = true;
                else if (arg.equals("--core-perf")) corePerf = true;
                else if (arg.equals("--no-core-perf")) corePerf = false;
                else if (arg.startsWith("--core-log-level="))
                    coreLogLevel = arg.substring("--core-log-level=".length());
                else if (arg.equals("--no-core-log")) coreLogLevel = "off";
                else if (arg.equals("--core-debug")) coreDebug = true;
                else if (arg.equals("--no-core-debug")) coreDebug = false;
                else if (arg.startsWith("--control-workers="))
                    controlWorkers = arg.substring("--control-workers=".length());
                else if (arg.startsWith("--actor-carriers-max="))
                    actorCarriersMax = arg.substring("--actor-carriers-max=".length());
                else if (arg.startsWith("--isolated-actors="))
                    isolatedActors = arg.substring("--isolated-actors=".length());
                else if (arg.startsWith("--threads="))
                    threads = arg.substring("--threads=".length());
                else if (arg.equals("--build-analysis")) buildAnalysis = true;
                else if (arg.equals("--require-full-guest-aot")) requireFullGuestAot = true;
                else if (arg.equals("--require-zero-guest-tracing-gc")) requireZeroGuestTracingGc = true;
                else if (arg.startsWith("--reachability-report=")) {
                    if (reachabilityReportPath != null) {
                        throw new UsageException("--reachability-report may be supplied only once");
                    }
                    reachabilityReportPath = arg.substring("--reachability-report=".length()).trim();
                    if (reachabilityReportPath.isEmpty()) {
                        throw new UsageException("--reachability-report requires a file path");
                    }
                }
                else if (arg.startsWith("--actor-state-manifest=")) {
                    actorStateManifestPath = singlePath(actorStateManifestPath, arg);
                } else if (arg.startsWith("--upgrade-from=")) {
                    upgradeFromPath = singlePath(upgradeFromPath, arg);
                }
                else if (arg.startsWith("--coverage-map=")) coverageMap = singlePath(coverageMap, arg);
                else if (arg.startsWith("--coverage-run=")) coverageRun = singlePath(coverageRun, arg);
                else if (arg.startsWith("--coverage-unit=")) coverageUnit = singlePath(coverageUnit, arg);
                else if (arg.startsWith("--coverage-test-id=")) coverageTest = singlePath(coverageTest, arg);
                else if (arg.equals("--no-prompt")) {
                    // Oreslang permissions never prompt. This Deno-compatible
                    // spelling is accepted so automation can state that intent.
                } else if (arg.startsWith("--permission-check=")) {
                    permissionCheckMode = PermissionCheckMode.parse(
                            arg.substring("--permission-check=".length()));
                } else if (arg.equals("--allow-all")) {
                    for (RuntimePermissions.Permission permission : RuntimePermissions.Permission.values()) {
                        permissionBuilder.allowAll(permission);
                        touchedPermissions.add(permission);
                    }
                } else if (parsePermissionFlag(arg, permissionBuilder, touchedPermissions)) {
                    // handled by the scoped Deno-style permission parser
                } else if (arg.startsWith("--define=")) {
                    String raw = arg.substring("--define=".length()).trim();
                    if (raw.isEmpty()) throw new IllegalArgumentException("--define requires name=value");
                    buildDefines.add(raw);
                } else if (arg.startsWith("--entry=")) {
                    String raw = arg.substring("--entry=".length()).trim();
                    if (raw.isEmpty()) throw new IllegalArgumentException("--entry requires a symbol name");
                    buildEntryPoints.add(raw);
                } else if (arg.startsWith("--mode=")) mode = arg.substring("--mode=".length());
                else if (arg.startsWith("--platform=")) {
                    platform = arg.substring("--platform=".length());
                    // Platform-variant library units (std/path) follow the platform.
                    if (platform.equals("windows") || platform.equals("macos") || platform.equals("linux"))
                        System.setProperty("atto.target.os", platform);
                }
                else if (arg.startsWith("--target-os=")) {
                    String os = arg.substring("--target-os=".length());
                    if (!java.util.Set.of("linux", "macos", "freebsd", "posix", "windows").contains(os))
                        throw new IllegalArgumentException(
                                "unknown --target-os (expected linux|macos|freebsd|posix|windows)");
                    System.setProperty("atto.target.os", os);
                }
                else if (arg.startsWith("--allow=")) {
                    String raw = arg.substring("--allow=".length());
                    if (raw.isBlank()) {
                        throw new UsageException("--allow requires a comma-separated capability list");
                    }
                    for (String value : raw.split(",", -1)) {
                        if (value.isBlank()) {
                            throw new UsageException("--allow cannot contain empty capabilities");
                        }
                        additionalCapabilities.add(IsolatePolicy.Capability.valueOf(
                                value.trim().toUpperCase(Locale.ROOT)));
                    }
                } else if (arg.startsWith("--actor-control-socket=")) {
                    actorControl = singlePath(actorControl, arg);
                } else if (arg.startsWith("--allow-host-class=")) {
                    String raw = arg.substring("--allow-host-class=".length()).trim();
                    if (raw.isEmpty()) {
                        throw new IllegalArgumentException("--allow-host-class requires a fully qualified Java class name");
                    }
                    if (raw.indexOf('#') >= 0)
                        throw new UsageException("method selectors require --allow-host-method, not --allow-host-class");
                    allowedHostClasses.add(raw);
                } else if (arg.startsWith("--allow-host-method=")) {
                    String raw = arg.substring("--allow-host-method=".length()).trim();
                    // Exact manifest validation happens in IsolatePolicy
                    // before building a guest Graal Context.
                    dev.oreslang.runtime.SafeHostMemberManifest.className(raw);
                    allowedHostClasses.add(raw);
                } else if (arg.startsWith("--")) {
                    throw new UsageException("unknown option: " + arg);
                } else if (filename == null) filename = arg;
                else throw new UsageException("only one .atto, .ores, or .java source file may be supplied");
            } catch (IllegalArgumentException invalidOption) {
                throw new UsageException(invalidOption.getMessage());
            }
        }

        if (actorControl != null && (checkOnly || analyzeOnly || buildAnalysis || qualifyClosedBufferedStdio
                || strictStandaloneAtto || coverageMap != null))
            throw new UsageException("--actor-control-socket needs a program that runs, without coverage or the strict standalone profile");
        if (!journals.isEmpty() && (checkOnly || analyzeOnly || buildAnalysis || qualifyClosedBufferedStdio
                || strictStandaloneAtto || strict || coverageMap != null))
            throw new UsageException("--journal needs a program that runs, without coverage, --strict-isolate or the strict standalone profile");
        if (!guestArguments.isEmpty() && (checkOnly || analyzeOnly || buildAnalysis || qualifyClosedBufferedStdio))
            throw new UsageException("guest arguments require ordinary source execution");
        if (qualifyClosedBufferedStdio && (strictStandaloneAtto || checkOnly || analyzeOnly
                || buildAnalysis || filename == null || !filename.endsWith(".atto")
                || !allowedHostClasses.isEmpty())) {
            throw new UsageException("--qualify-closed-buffered-stdio-v1 requires an explicit standalone .atto execution without other analysis profiles or host imports");
        }
        if (strictStandaloneAtto && (analyzeOnly || buildAnalysis)) {
            throw new UsageException("--strict-atto-standalone supports execution and --check only");
        }
        // Report mutually exclusive CLI flags before opening/discovering a file.
        // An invalid invocation is status 2 even when the source path is absent.
        if ((checkOnly && buildAnalysis) || (analyzeOnly && (checkOnly || buildAnalysis))) {
            throw new UsageException("--analyze, --check and --build-analysis are mutually exclusive");
        }
        // Any other mode would ignore the upgrade check and look like it had passed.
        boolean actorUpgrade = actorStateManifestPath != null || upgradeFromPath != null;
        if (actorUpgrade && (!checkOnly || strictStandaloneAtto)) {
            throw new UsageException("--actor-state-manifest and --upgrade-from require --check");
        }
        if (reachabilityReportPath != null && !buildAnalysis) {
            throw new UsageException("--reachability-report requires --build-analysis");
        }

        final CoreLog.Level admittedLogLevel;
        try {
            admittedLogLevel = CoreLog.Level.parse(coreLogLevel);
        } catch (IllegalArgumentException badLogLevel) {
            throw new UsageException(badLogLevel.getMessage());
        }
        CoreLog.configure(admittedLogLevel);
        CorePerf.configure(corePerf);
        CoreDebug.configure(coreDebug);
        applyThreadBudget(controlWorkers, actorCarriersMax);
        applyIsolatedActors(isolatedActors);
        applyThreads(threads);
        try {
            NativeBuildMode.requireCompatible(ExecutionProfile.parse(mode, platform));
        } catch (IllegalArgumentException invalidOption) {
            throw new UsageException(invalidOption.getMessage());
        }
        // Admission happens before source discovery or guest execution. A
        // Native Image of the Java host and a disabled collector do not
        // constitute an authenticated guest AOT / ownership-drop proof.
        if (requireFullGuestAot && !NativeBuildMode.fullGuestAotProven()) {
            throw new UsageException("--require-full-guest-aot denied: this build "
                    + "does not contain certified compiled guest machine code");
        }
        if (requireZeroGuestTracingGc && !NativeBuildMode.zeroGuestTracingGcProven()) {
            throw new UsageException("--require-zero-guest-tracing-gc denied: "
                    + "guest ownership/drop lowering is not certified");
        }
        Path path;
        if (filename == null) {
            OresProjectConfig project = OresProjectConfig.discover(
                    Path.of("").toAbsolutePath().normalize(),
                    System.getenv());
            path = project.mainEntrypoint().orElse(null);
            if (path == null) {
                printUsage();
                System.err.println("or define [entrypoints].main in .atto.toml, .atto.cli.toml, .atto.daemon.toml or "
                        + OresProjectConfig.ATTO_MANIFEST_NAME
                        + " (legacy: " + OresProjectConfig.MANIFEST_NAME + ")");
                return 2;
            }
            filename = path.toString();
        } else {
            try {
                path = Path.of(filename);
            } catch (java.nio.file.InvalidPathException invalidPath) {
                throw new UsageException("invalid source path: " + invalidPath.getMessage());
            }
        }
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("not a file: " + path);

        if (strictStandaloneAtto && !filename.endsWith(".atto")) {
            throw new UsageException("--strict-atto-standalone requires .atto source");
        }
        String directOresSource = !strictStandaloneAtto && isGuestSourceFile(filename) ? readBoundedOresSource(path) : null;
        if (directOresSource != null && !strictStandaloneAtto) {
            formatSyntaxWarnings(path, directOresSource).forEach(System.err::println);
            formatSelectReturnWarnings(path, directOresSource).forEach(System.err::println);
        }

        // How many threads a program may run is the limit of --threads, which is 0 by default.
        IsolatePolicy policy = strict ? IsolatePolicy.strictFaas()
                : IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.THREAD_CREATE);
        if (!additionalCapabilities.isEmpty()) {
            policy = policy.withCapabilities(additionalCapabilities.toArray(IsolatePolicy.Capability[]::new));
        }

        final RuntimePermissions permissions;
        if (touchedPermissions.isEmpty()) {
            permissions = RuntimePermissions.fromCapabilities(policy.capabilities());
        } else {
            permissions = permissionBuilder.build();

            // A Deno-style permission flag is the authority for its category.
            // Remove any inherited/generic coarse grant, then restore it only
            // when the scoped policy grants at least one resource.
            for (RuntimePermissions.Permission permission : touchedPermissions) {
                policy = policy.withoutCapabilities(permission.capability());
            }
            Set<IsolatePolicy.Capability> scopedCapabilities = permissions.grantedCapabilities();
            if (!scopedCapabilities.isEmpty()) {
                policy = policy.withCapabilities(
                        scopedCapabilities.toArray(IsolatePolicy.Capability[]::new));
            }
        }

        if (buildAnalysis) {
            if (!isGuestSourceFile(filename)) {
                throw new UsageException("--build-analysis requires a .atto or .ores source file");
            }
            String source = directOresSource;
            if (permissionCheckMode == PermissionCheckMode.COMPILE) {
                OresCompiler.validateForIsolate(source, policy);
            }
            Map<String, String> defines = BuildOptions.mergeDefines(System.getenv(), buildDefines);
            Set<String> entries = buildEntryPoints.isEmpty() ? Set.of("main") : Set.copyOf(buildEntryPoints);
            BuildOptions buildOptions = new BuildOptions(defines, entries, false);
            final TreeShaker.Result result;
            try {
                result = OresCompiler.compileForBuild(directOresSource, buildOptions);
            } catch (IllegalArgumentException error) {
                System.err.println(formatCheckDiagnostic(path, error));
                return 1;
            }

            if (reachabilityReportPath != null) {
                final Path reportPath;
                try {
                    reportPath = Path.of(reachabilityReportPath);
                } catch (java.nio.file.InvalidPathException invalidPath) {
                    throw new UsageException(
                            "invalid reachability report path: " + invalidPath.getMessage());
                }
                String report = ReachabilityReport.render(
                        result,
                        buildOptions,
                        "graal",
                        "analysis",
                        "graal-" + platform,
                        "executable");
                Files.writeString(reportPath, report + System.lineSeparator());
            }

            System.out.println("tree-shake retained:");
            result.retainedSymbols().stream().sorted().forEach(symbol -> System.out.println("  + " + symbol));
            System.out.println("tree-shake removed:");
            result.removedSymbols().stream().sorted().forEach(symbol -> System.out.println("  - " + symbol));
            return 0;
        }

        if (!buildDefines.isEmpty() || !buildEntryPoints.isEmpty() || reachabilityReportPath != null) {
            throw new UsageException("--define/--entry/--reachability-report require --build-analysis until the artifact build command is wired");
        }

        if (analyzeOnly) {
            if (!isGuestSourceFile(filename)) {
                throw new UsageException("--analyze requires a .atto or .ores guest source");
            }
            // Use the real linked-admission frontend: no guest execution,
            // LLVM IR or emitted build artifacts. No fake success from a
            // formatter stub or syntactic token-only scanner.
            try {
                LinkedProgramRunner.validate(
                        path, System.getenv(), policy, permissionCheckMode);
                Ast.Program checked = OresCompiler.parseAndTypeCheck(directOresSource);
                CompilerEffectAnalysisV0.Report report = CompilerEffectAnalysisV0.analyze(checked);
                for (String record : report.records()) System.out.println(record);
                return report.exitStatus();
            } catch (Exception error) {
                System.err.println(formatCheckDiagnostic(path, error));
                return 1;
            }
        }

        if (checkOnly) {
            try {
                var build = LinkedProgramRunner.validate(
                        path,
                        System.getenv(),
                        policy,
                        permissionCheckMode, strictStandaloneAtto);
                if (actorUpgrade) {
                    return checkActorUpgrade(path, directOresSource, upgradeFromPath, actorStateManifestPath);
                }
            } catch (Exception error) {
                System.err.println(formatCheckDiagnostic(path, error));
                return 1;
            }
            return 0;
        }

        ExecutionProfile profile = ExecutionProfile.parse(mode, platform);
        if (qualifyClosedBufferedStdio) {
            return LinkedProgramRunner.qualifyClosedBufferedStdio(path, directOresSource, policy,
                    permissions, permissionCheckMode, profile, System.out, System.err);
        }
        if (strictStandaloneAtto) {
            return LinkedProgramRunner.runWithGuestArguments(
                    path, policy, permissions, permissionCheckMode, profile, allowedHostClasses,
                    System.getenv(), policy.capabilities().contains(IsolatePolicy.Capability.STDIN)
                            ? System.in : null, System.out, System.err, true, guestArguments).exitStatus();
        }
        boolean coverage = coverageMap != null || coverageRun != null || coverageUnit != null || coverageTest != null;
        if (coverage) {
            if (coverageMap == null || coverageRun == null || coverageUnit == null || coverageTest == null)
                throw new UsageException("coverage needs --coverage-map=FILE, --coverage-run=FILE, "
                        + "--coverage-unit=logical/path.atto and --coverage-test-id=ID together");
            try (var session = dev.oreslang.compiler.AttoCoverageV1.open(coverageUnit)) {
                boolean passed = false;
                try {
                    int status = LinkedProgramRunner.runWithGuestArguments(path, policy, permissions, permissionCheckMode,
                            profile, allowedHostClasses, System.getenv(), null, System.out, System.err,
                            false, guestArguments).exitStatus();
                    passed = true;
                    return status;
                } finally {
                    var output = session.output(coverageTest, passed);
                    if (output != null) {
                        Files.writeString(Path.of(coverageMap), output.map());
                        Files.writeString(Path.of(coverageRun), output.run());
                    }
                }
            }
        }
        return LinkedProgramRunner.runWithGuestArguments(path, policy, permissions, permissionCheckMode, profile,
                allowedHostClasses, System.getenv(),
                policy.capabilities().contains(IsolatePolicy.Capability.STDIN) ? System.in : null,
                System.out, System.err, false, guestArguments,
                actorControl == null ? null : Path.of(actorControl), journals).exitStatus();
    }

    // Preserve legacy .ores while admitting new AttoLang .atto with the same
    // bounded UTF-8 reader, warnings, compiler gates, and permission checks.
    private static boolean isGuestSourceFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ores") || lower.endsWith(".atto");
    }

    /**
     * Advisory AST safety diagnostics. Only accepted forms:
     * --static-safety source.ores
     * --static-safety --fail-on=warning source.ores
     * --static-safety --fail-on=never source.ores
     *
     * Source must first pass normal type and ownership checks. JSON output
     * never represents a verified temporal/security/termination certificate.
     */
    private static int runStaticSafety(String[] args) throws IOException {
        if (args.length < 2 || args.length > 3 || !args[0].equals("--static-safety"))
            throw new UsageException("--static-safety accepts only [--fail-on=never|warning] source.ores");
        boolean failOnWarning = false;
        String filename;
        if (args.length == 2) {
            filename = args[1];
        } else {
            if (args[1].equals("--fail-on=warning")) failOnWarning = true;
            else if (!args[1].equals("--fail-on=never"))
                throw new UsageException("invalid --static-safety failure policy");
            filename = args[2];
        }
        if (filename.startsWith("--") || !filename.endsWith(".ores"))
            throw new UsageException("--static-safety requires exactly one .ores source file");
        final Path path;
        try {
            path = Path.of(filename);
        } catch (java.nio.file.InvalidPathException invalid) {
            throw new UsageException("invalid static-safety source path: " + invalid.getMessage());
        }
        if (!Files.isRegularFile(path)) throw new UsageException("not a source file: " + path);
        var findings = OresCompiler.analyzeStaticSafety(readBoundedOresSource(path));
        System.out.println(dev.oreslang.compiler.StaticSafetyReport.render(findings));
        return failOnWarning && !findings.isEmpty() ? 1 : 0;
    }

    // Share admission policy with the linked-unit loader, including imports.
    private static String readBoundedOresSource(Path path) throws IOException {
        return dev.oreslang.runtime.BoundedSourceReader.readUtf8(path);
    }

    private static String singlePath(String prior, String option) {
        String value = option.substring(option.indexOf('=') + 1).trim();
        if (prior != null || value.isEmpty()) {
            throw new UsageException(option.substring(0, option.indexOf('=')) + " requires exactly one file path");
        }
        return value;
    }

    /** Refuse a non-derivable actor upgrade; write the new manifest only when it is admitted. */
    private static int checkActorUpgrade(Path path, String source, String upgradeFrom, String manifest)
            throws IOException {
        if (source == null) throw new IllegalArgumentException("actor upgrade check requires .atto source");
        var actors = dev.oreslang.nodes.OresEvalRootNode.actorUpgradeIdentities(
                OresCompiler.parseAndTypeCheck(source), path.toString(),
                dev.oreslang.runtime.AttoCheckedI64Profile.select(source));
        if (actors.isEmpty()) throw new IllegalArgumentException("actor upgrade check requires an actor definition");
        if (upgradeFrom != null) {
            List<String> refusals = AttoActorStateManifestV1.refusals(
                    AttoActorStateManifestV1.parse(Files.readString(Path.of(upgradeFrom))), actors);
            for (String refusal : refusals) {
                System.err.println(formatCheckDiagnostic(path, new IllegalArgumentException(refusal)));
            }
            if (!refusals.isEmpty()) return 1;
        }
        if (manifest != null) {
            Path output = Path.of(manifest);
            if (Files.exists(output) && Files.isSameFile(output, path)) {
                throw new IllegalArgumentException("actor state manifest must not overwrite source input");
            }
            Files.writeString(output, AttoActorStateManifestV1.render(actors));
        }
        return 0;
    }

    private static final class UsageException extends IllegalArgumentException {
        UsageException(String message) { super(message); }
    }

    private static boolean parsePermissionFlag(
            String arg,
            RuntimePermissions.Builder builder,
            EnumSet<RuntimePermissions.Permission> touched) {
        for (RuntimePermissions.Permission permission : RuntimePermissions.Permission.values()) {
            String allow = "--allow-" + permission.cliName();
            String deny = "--deny-" + permission.cliName();

            if (arg.equals(allow)) {
                builder.allowAll(permission);
                touched.add(permission);
                return true;
            }
            if (arg.startsWith(allow + "=")) {
                String scopes = arg.substring((allow + "=").length());
                requirePermissionScopes(arg, scopes);
                builder.allowCsv(permission, scopes);
                touched.add(permission);
                return true;
            }
            if (arg.equals(deny)) {
                builder.denyAll(permission);
                touched.add(permission);
                return true;
            }
            if (arg.startsWith(deny + "=")) {
                String scopes = arg.substring((deny + "=").length());
                requirePermissionScopes(arg, scopes);
                builder.denyCsv(permission, scopes);
                touched.add(permission);
                return true;
            }
        }
        return false;
    }

    private static void requirePermissionScopes(String option, String scopes) {
        if (scopes.isBlank()) {
            throw new IllegalArgumentException(option.substring(0, option.indexOf('='))
                    + " requires a non-empty comma-separated scope or the bare flag for all");
        }
    }

    /**
     * Thread budget flags (flags-2-env: .cli-flags.toml). A flag overrides its
     * ORES_* variable; either one overrides the matching -D property. Applied
     * before the context exists, since the VM reads them at construction.
     */
    static void applyThreadBudget(String controlWorkers, String actorCarriersMax) {
        if (controlWorkers != null) {
            System.setProperty("ores.runtime.control.parallelism",
                    Integer.toString(boundedCount("--control-workers", controlWorkers, 64)));
        }
        if (actorCarriersMax != null) {
            String value = actorCarriersMax.trim();
            if (value.equalsIgnoreCase("auto")) {
                System.clearProperty("ores.runtime.actor.max-carriers");
            } else {
                System.setProperty("ores.runtime.actor.max-carriers",
                        Integer.toString(boundedCount("--actor-carriers-max", value, 1024)));
            }
        }
    }

    /** Without the flag the runtime reads ATTO_ISOLATED_ACTORS, or allows 64. */
    static void applyIsolatedActors(String limit) {
        if (limit == null) return;
        String value = limit.trim();
        if (!value.equals("0")) value = Integer.toString(boundedCount("--isolated-actors", value, 1024));
        System.setProperty("ores.runtime.actor.isolated-actors", value);
    }

    /** Without the flag the runtime reads ATTO_THREADS, or allows none. */
    static void applyThreads(String limit) {
        if (limit == null) return;
        String value = limit.trim();
        if (!value.equals("0")) value = Integer.toString(boundedCount("--threads", value, 1024));
        System.setProperty("ores.runtime.threads", value);
    }

    private static int boundedCount(String flag, String raw, int max) {
        try {
            int value = Integer.parseInt(raw.trim());
            if (value >= 1 && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new UsageException(flag + " must be an integer in [1," + max + "]: " + raw);
    }

    private static void printUsage() {
        System.err.println(
                "usage: oreslang-compiler [--check|--analyze|--build-analysis] "
                        + "[--control-workers=N] [--actor-carriers-max=N|auto] [--isolated-actors=N] [--threads=N] "
                        + "[--permission-check=runtime|compile] [--allow-all] "
                        + "[--allow-read[=PATH,...]] [--deny-read[=PATH,...]] "
                        + "[--allow-write[=PATH,...]] [--deny-write[=PATH,...]] "
                        + "[--allow-net[=HOST[:PORT],...]] [--deny-net[=HOST[:PORT],...]] "
                        + "[--allow-env[=NAME,...]] [--deny-env[=NAME,...]] "
                        + "[--allow-run[=CMD,...]] [--deny-run[=CMD,...]] "
                        + "[--allow-sys[=API,...]] [--deny-sys[=API,...]] "
                        + "[--allow-ffi[=PATH,...]] [--deny-ffi[=PATH,...]] "
                        + "[--allow-import[=PATH,...]] [--deny-import[=PATH,...]] "
                        + "[--no-prompt] [--define=name=value ...] [--entry=symbol ...] [--reachability-report=FILE] "
                        + "[--strict-isolate] [--strict-atto-standalone] [--core-perf|--no-core-perf] [--core-debug|--no-core-debug] "
                        + "[--qualify-closed-buffered-stdio-v1] "
                        + "[--core-log-level=off|error|warn|info|debug|trace] [--no-core-log] [--mode=aot|jit|hybrid] "
                        + "[--platform=server|windows|macos|linux|android|ios] "
                        + "[--journal FILE]... [--actor-control-socket=PATH] [--allow=CAP,...] [--allow-host-class=java.util.ArrayList ...] [--allow-host-method=java.lang.Long#sum(long,long)] "
                        + "[file.atto|file.ores|file.java] [-- GUEST_ARG...]");
        System.err.println(
                "       oreslang-compiler --static-safety [--fail-on=never|warning] file.ores "
                + "(advisory JSON, not a security or termination certificate)");
    }

    static List<String> formatSyntaxWarnings(Path path, String source) {
        try {
            Path normalized = path.toAbsolutePath().normalize();
            return Parser.parseWithWarnings(source).warnings().stream()
                    .map(warning -> normalized
                            + ":" + warning.line()
                            + ":" + warning.column()
                            + ": warning: " + warning.message())
                    .toList();
        } catch (IllegalArgumentException ignored) {
            // The normal compile/check path will report the authoritative parse
            // error. Do not replace it with a secondary warning-scan failure.
            return List.of();
        }
    }

    /**
     * Report no-result select arm returns on the normal CLI path, not only
     * through the programmatic diagnostics API. The linked program compiler
     * remains the authoritative checker; a failed preliminary analysis must
     * not mask imports, source errors, or the normal diagnostic location.
     */
    static List<String> formatSelectReturnWarnings(Path path, String source) {
        try {
            Path normalized = path.toAbsolutePath().normalize();
            return OresCompiler.parseAndTypeCheckWithDiagnostics(source).warnings().stream()
                    .map(warning -> normalized + ": warning: " + warning)
                    .toList();
        } catch (IllegalArgumentException ignored) {
            // Linked modules may need the import graph before full typechecking;
            // always let the authoritative compiler report the actual error.
            return List.of();
        }
    }

    /** Keep CLI diagnostics bounded and safe to print on an ANSI terminal. */
    private static String safeDiagnosticText(String value) {
        if (value == null || value.isBlank()) return "<unknown error>";
        StringBuilder safe = new StringBuilder(Math.min(2048, value.length()));
        for (int i = 0; i < value.length() && safe.length() < 2048; i++) {
            char ch = value.charAt(i);
            // Reject ASCII/C1 controls and Unicode format controls (including
            // bidi overrides and zero-width reordering) in untrusted text.
            safe.append(Character.isISOControl(ch)
                    || Character.getType(ch) == Character.FORMAT ? '?' : ch);
        }
        if (value.length() > 2048) safe.append("...");
        return safe.toString();
    }

    private static String diagnosticUnit(Path entry, String sourceId) {
        Path fallback = entry.toAbsolutePath().normalize();
        try {
            Path unit = Path.of(sourceId).toAbsolutePath().normalize();
            Path cwd = Path.of("").toAbsolutePath().normalize();
            if (unit.startsWith(cwd)) return safeDiagnosticText(cwd.relativize(unit).toString());
            Path parent = fallback.getParent();
            if (parent != null && unit.startsWith(parent))
                return safeDiagnosticText(parent.relativize(unit).toString());
            // Avoid printing out-of-workspace absolute paths in CI logs.
            return safeDiagnosticText(unit.getFileName() == null ? "<source>" : unit.getFileName().toString());
        } catch (java.nio.file.InvalidPathException invalid) {
            return "<source>";
        }
    }

    static String formatCheckDiagnostic(Path path, Exception error) {
        String unit = diagnosticUnit(path, path.toString());
        String message = error.getMessage();
        String context = "";
        if (error instanceof SourceUnitDiagnosticException linked) {
            unit = diagnosticUnit(path, linked.unitId());
            message = linked.detail();
            if (!linked.moduleName().isBlank())
                context += "[module: " + safeDiagnosticText(linked.moduleName()) + "] ";
            if (!linked.namespaceName().isBlank())
                context += "[namespace: " + safeDiagnosticText(linked.namespaceName()) + "] ";
        }
        if (message == null || message.isBlank()) message = error.getClass().getSimpleName();
        Matcher matcher = POSITIONED_DIAGNOSTIC.matcher(message);
        if (matcher.matches()) {
            return unit + ":" + matcher.group(1)
                    + ":" + matcher.group(2)
                    + ": error: " + context + safeDiagnosticText(matcher.group(3));
        }
        return unit + ":1:1: error: " + context + safeDiagnosticText(message);
    }
}
