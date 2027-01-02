package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import dev.oreslang.runtime.DeclarativeSupervisor;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.BorrowMirAuditV1;
import dev.oreslang.types.BorrowMirLoanReplayV3;

/** Trusted compiler front-end API for build systems and isolate admission. */
public final class OresCompiler {
    private OresCompiler() { }

    /** Checked ordinary code and a separate CONTROL plan. The host still selects
     * the root domain and supplies the linked executors. No automatic spawn. */
    public record SupervisedUnit(String actorSource, Ast.Program actors,
                                 DeclarativeSupervisor.Program supervision) { }

    /** Closed single-file profile: ordinary declarations followed by a supervisor tree.
     * Use token positions so strings and comments cannot introduce a declaration. */
    public static SupervisedUnit compileSupervised(String source) {
        var tokens = new Lexer(source).scan();
        for (int i = 0; i + 2 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() != Token.Type.DEFINE) continue;
            Token kind = tokens.get(i + (tokens.get(i + 1).type() == Token.Type.PUB ? 2 : 1));
            if (kind.type() != Token.Type.IDENT || !kind.lexeme().equals("supervisor")) continue;

            int offset = 0;
            for (int line = 1; line < token.line();) {
                char ch = source.charAt(offset++);
                if (ch == '\r') {
                    if (source.charAt(offset) == '\n') offset++;
                    line++;
                } else if (ch == '\n') line++;
            }
            offset += token.column() - 1;
            if (!source.startsWith("define", offset)) throw new IllegalArgumentException("invalid source position");
            // Keep the closed suffix grammar, but validate child arguments
            // against declarations in the same source unit.
            var suffix = new dev.oreslang.parser.SupervisorParser(tokens, i);
            while (!suffix.atEnd()) suffix.declaration();
            var plan = DeclarativeSupervisor.checkedTree(Parser.parse(source)).orElseThrow();
            String ordinary = source.substring(0, offset);
            Ast.Program checked = parseAndTypeCheck(ordinary);
            if (!checked.imports().isEmpty()) throw new IllegalArgumentException("supervised unit requires local actors");
            var required = new java.util.HashSet<>(plan.requiredActors());
            for (var module : checked.modules()) {
                if (!module.name().equals(Parser.ROOT_MODULE)) continue;
                for (var decl : module.declarations()) {
                    if (!(decl instanceof Ast.ClassDecl type)) continue;
                    if (plan.supervisorNames().contains(type.name())) {
                        throw new IllegalArgumentException("duplicate supervisor type " + type.name());
                    }
                    if (!required.remove(type.name())) continue;
                    if (type.actorKind() != Ast.ActorKind.SHARED || type.isAbstract()
                            || !type.genericParameters().isEmpty() || type.constructor() != null
                            || !type.actorMessageContract().initInts().isEmpty()
                            || type.methods().stream().noneMatch(m -> m.name().equals("receive"))) {
                        throw new IllegalArgumentException("expected a concrete shared actor " + type.name());
                    }
                }
            }
            if (!required.isEmpty()) throw new IllegalArgumentException("missing local actors " + required);
            return new SupervisedUnit(ordinary, checked, plan);
        }
        throw new IllegalArgumentException("expected a supervisor declaration");
    }

    /**
     * Opt-in first protected-state MIR slice. This executes the production
     * parser first, then admits only one verified i64 state-root region.
     * It does NOT bypass or relax ordinary TypeChecker/OwnershipChecker
     * admission for general compilation and does not claim native AOT.
     */
    public static ProtectedScalarMirV1.Plan compileProtectedScalarI64(String source) {
        return ProtectedScalarMirV1.lower(Parser.parse(source));
    }

    /**
     * Opt-in source-AST -> actor-owned scalar state MIR. Only the verified
     * single-field/single-critical-method subset may construct the executor.
     * This is NOT general critical lowering, a runnable guest main(), or AOT.
     */
    public static dev.oreslang.runtime.SealedActorScalarMirV1.Plan
            compileSealedActorScalarI64(String source) {
        return dev.oreslang.runtime.SealedActorScalarMirV1.lower(source);
    }

    /** Explicit experimental compiler profile, separate from general pointerless grammar.
     * The promoted scalar program still enters the normal checked-i64 type/ownership pipeline.
     * This API returns checked AST only, not a native executable or AOT receipt.
     */
    public static Ast.Program compileReusableScalarSlotV1(String source) {
        return parseAndTypeCheckNumericProfile(ReusableScalarSlotV1.lower(source), true);
    }

    /**
     * Opt-in initial fixed-local class loan profile. Elaborates the restricted
     * parsed AST into explicit shared loan operations before normal type and
     * ownership admission. Ordinary legacy parsing is unchanged.
     * Single-unit, sequential scalar-field classes only; no AOT claim.
     */
    public static Ast.Program parseAndTypeCheckImplicitLocalLoansV1(String source) {
        if (source == null || source.length() > 65536)
            throw new IllegalArgumentException("E_LOCAL_LOAN_PROFILE: source budget");
        return analyze(ImplicitLocalLoanProfileV1.elaborate(Parser.parse(source)));
    }

    public static Ast.Program parseAndTypeCheck(String source) {
        Ast.Program parsed = Parser.parse(source);
        // Imports of compiler-owned core/alloc/std units are typed against
        // their checked interfaces even for a single source.
        Ast.Program linked = parsed.imports().isEmpty() ? null
                : dev.oreslang.runtime.LinkedProgramRunner.checkAgainstCompilerLibraries(source);
        if (linked != null) return linked;
        return parseAndTypeCheckNumericProfile(source,
                dev.oreslang.runtime.AttoCheckedI64Profile.select(source));
    }

    /** Numeric profile is selected by the trusted source boundary, independently
     * of the stricter source syntax/effect admission lane. */
    public static Ast.Program parseAndTypeCheckNumericProfile(String source, boolean checkedI64) {
        TypeChecker.TypeCheckResult checked = TypeChecker.checkTypesWithDiagnostics(
                Parser.parse(source), false, dev.oreslang.types.AutomaticPrelude.Profile.HOSTED, checkedI64);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /** Compile-time target profile for the automatic core/alloc prelude. */
    public static Ast.Program parseAndTypeCheck(
            String source, dev.oreslang.types.AutomaticPrelude.Profile preludeProfile) {
        return analyze(Parser.parse(source), preludeProfile);
    }

    /**
     * Opt-in AST and conservative ownership/effect check ONLY. This returns
     * declaration metadata, never executable bytecode or runtime authority.
     * parseAndTypeCheck continues rejecting singleton source.
     */
    public static java.util.List<Ast.SingletonDecl> checkSingletonDeclarationsOnly(String source) {
        return SingletonCheckOnly.check(Parser.parseSingletonsCheckOnly(source));
    }

    /**
     * Opt-in source compiler bridge for deeply immutable singleton literals.
     * The checked code-unit identity must come from trusted module resolution.
     * This does NOT enable ordinary guest singleton execution, mutable state,
     * or implicit cross-isolate sharing. Normal parseAndTypeCheck stays closed.
     */
    public static SingletonSnapshotCompilerV1.Compiled compileSingletonSnapshotOnly(
            String source, String checkedCodeUnitId) {
        return SingletonSnapshotCompilerV1.compile(source, checkedCodeUnitId);
    }

    /**
     * Inspect member-selection syntax only after normal type/ownership admission.
     * No physical layout or performance conclusion is implied.
     */
    public static TypedLayoutAccessEvidence.Report inspectLayoutAccesses(String source) {
        return TypedLayoutAccessEvidence.inspectSource(source);
    }

    /**
     * Opt-in, conservative transitive effect admission on the actual
     * parser/typechecker/ownership-checked AST. This narrow version checks
     * only closed-world scalar callables; unsupported host APIs, imported
     * libraries, classes and actor lifecycles fail closed.
     *
     * Successful static analysis is NOT a runtime permission, AOT guest
     * build, deterministic scheduler proof or hard-real-time certification.
     */
    public static CompilerTypedEffectV1.Report analyzeEffectProfileV1(
            String source, CompilerTypedEffectV1.Profile profile) {
        return CompilerTypedEffectV1.analyzeChecked(parseAndTypeCheck(source), profile);
    }

    /**
     * Check real AttoLang source (syntax, types and ownership) before
     * inspecting call-site-specialized Option/Result callback effects.
     *
     * V1 is a fail-closed, partial analysis report, NOT source-language pure
     * admission and NOT a generated guest/native executable.
     */
    public static FunctionalCallbackEffectAnalysisV1.Report analyzeFunctionalCallbacksV1(
            String source) {
        return FunctionalCallbackEffectAnalysisV1.analyzeChecked(
                parseAndTypeCheck(source));
    }

    /**
     * Explicit, opt-in Atto v1/v2 callable-body admission through the REAL
     * parser, strict TypeChecker and OwnershipChecker. Never change the
     * unversioned JVM/Truffle source default or accept an unverified import
     * graph under a local-only language-version selection.
     *
     * This returns a checked AST for a trusted one-shot Truffle guest lease;
     * it does not claim general actor/suspension or native-AOT parity.
     */
    public static Ast.Program parseAndTypeCheckVersionedAtto(String source, int version) {
        Ast.Program program = Parser.parseVersionedAtto(source, version);
        if (!program.imports().isEmpty()) {
            throw new IllegalArgumentException(
                    "ATTO_LANGUAGE_VERSION_IMPORT_GRAPH_UNVERIFIED: imported units must be checked under the same version");
        }
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithDiagnostics(program, true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /**
     * Run the real Parser -> TypeChecker -> OwnershipChecker only once while
     * collecting a bounded, fail-closed MIR shadow event stream.
     *
     * This does not run the Rust oracle or certify compiled guest execution.
     * The ordinary production compilation entry point remains unchanged.
     */
    public static BorrowMirAuditV1.Report analyzeBorrowMirV1(String source) {
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithDiagnostics(Parser.parse(source));
        return OwnershipChecker.checkWithBorrowMirAuditV1(
                checked.program(), checked.shortInferredAliases());
    }

    /** Direct parameter-return diagnostic observer; not a guest or drop certificate. */
    public static BorrowMirAuditV1.Report analyzeAffineReturnMirV2(String source) {
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithDiagnostics(Parser.parse(source));
        return OwnershipChecker.checkWithAffineReturnAuditV2(
                checked.program(), checked.shortInferredAliases());
    }

    /** Restricted lexical parameter-loan diagnostic observation. */
    public static BorrowMirLoanReplayV3.Report analyzeParameterLoanMirV3(String source) {
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithDiagnostics(Parser.parse(source));
        return OwnershipChecker.checkWithParameterLoanAuditV3(
                checked.program(), checked.shortInferredAliases());
    }

    /**
     * Explicit AttoLang strict-v1 *front-end* admission for AOT build pipelines.
     * It emits a checked AST, not native code or a guest-AOT proof. The caller
     * must still use an AOT backend and verify a program-specific executable.
     */
    public static Ast.Program parseAndTypeCheckStrictAtto(String source) {
        return parseAndTypeCheckStrictAtto(source, false);
    }

    /** Reserved for the concrete checked-i32 primitive native admission path. */
    static Ast.Program parseAndTypeCheckCheckedI32PrimitiveAtto(String source) {
        return parseAndTypeCheckStrictAtto(source, true);
    }

    private static Ast.Program parseAndTypeCheckStrictAtto(String source, boolean checkedI32Primitive) {
        Ast.Program program = Parser.parseStrictAtto(source);
        // Profile evidence must cover the complete compilation closure.
        // The single-unit API cannot validate imported source transitively,
        // so fail closed rather than linking a legacy-checked dependency.
        if (!program.imports().isEmpty()) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_IMPORT_GRAPH_UNVERIFIED: every imported unit must use the same source profile");
        }
        TypeChecker.TypeCheckResult checked = checkedI32Primitive
                ? TypeChecker.checkCheckedI32PrimitiveTypes(program)
                : TypeChecker.checkTypesWithDiagnostics(program, true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /**
     * Validate a complete source graph under the strict profile. Every source
     * unit, including import targets, must be supplied and checked; unresolved
     * external imports fail closed. Returns linked checked AST units, not an
     * emitted native program or proof of AOT execution.
     */
    public static IncrementalCompiler.BuildResult parseAndTypeCheckStrictAttoGraph(
            java.util.Map<String, String> sources,
            java.util.Map<String, java.util.Map<String, String>> importResolutions) {
        return new IncrementalCompiler().compileStrictAtto(sources, importResolutions);
    }

    /**
     * Compile a restricted source-checked affine transfer/drop instruction
     * plan. The result is compiler IR, not native code or runtime admission.
     */
    public static AffineDropPlanV1.Plan elaborateAffineDropsStrictAtto(String source) {
        return AffineDropPlanV1.lowerChecked(parseAndTypeCheckStrictAtto(source));
    }

    /**
     * Opt-in, checked-source ownership-token CFG audit for the restricted
     * affine-drop profile. No physical placement or runtime certification.
     */
    public static AffineDropCfgAuditV1.Report auditAffineDropCfgStrictAtto(String source) {
        return AffineDropCfgAuditV1.audit(elaborateAffineDropsStrictAtto(source));
    }

    /** Opt-in checked-source cyclic ownership audit; not a native allocation certificate. */
    public static CheckedLoopLifetimeCfgV1.Report auditLoopLifetimeCfgStrictAtto(String source) {
        return CheckedLoopLifetimeCfgV1.lowerChecked(parseAndTypeCheckStrictAtto(source));
    }

    /** Experimental checked source -> scalar defer lifetime CFG -> logical frame plan.
     * No executable closure lowering or physical allocation claim. Unsupported
     * source shapes fail closed instead of falling back to a heap closure.
     */
    public static ScalarDeferFrameAdmissionV1.Plan elaborateScalarDeferFrameV1(
            String source, int stackBudget) {
        if (source == null || source.length() > 65536)
            throw new IllegalArgumentException("E_SCALAR_DEFER_FRAME_V1: source budget");
        Ast.Program parsed = Parser.parse(source);
        if (!parsed.imports().isEmpty())
            throw new IllegalArgumentException("E_SCALAR_DEFER_FRAME_V1: imports unsupported");
        return ScalarDeferFrameAdmissionV1.lowerChecked(analyze(parsed), stackBudget);
    }

    /** Strict source-profile front end for closed-world build optimization. */
    public static TreeShaker.Result compileForBuildStrictAtto(
            String source, BuildOptions options) {
        return TreeShaker.shake(parseAndTypeCheckStrictAtto(source), options);
    }

    /** Runs the complete front-end admission policy on an already parsed program. */
    public static Ast.Program analyze(Ast.Program program) {
        TypeChecker.TypeCheckResult checked = TypeChecker.checkTypesWithDiagnostics(program);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /** Runs type and ownership admission using the explicitly selected prelude profile. */
    public static Ast.Program analyze(
            Ast.Program program, dev.oreslang.types.AutomaticPrelude.Profile preludeProfile) {
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithDiagnostics(program, preludeProfile);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /** Imported module contracts participate in type proofs, not runtime declarations. */
    public static Ast.Program analyze(
            Ast.Program program, java.util.Map<String, Ast.InterfaceDecl> importedContracts) {
        TypeChecker.TypeCheckResult checked =
                TypeChecker.checkTypesWithLinkedMetadataWithDiagnostics(
                        program, java.util.Map.of(), java.util.Map.of(), importedContracts);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /**
     * Minted only by OresCompiler after Oreslang type and ownership admission.
     * Unlike AnalysisResult (a presentation value), this class has no public
     * constructor and must not be decoded or synthesized from cache contents.
     *
     * Currently local-only: a cross-file admitted snapshot must instead be
     * constructed by the future trusted SCC linker after linked resolution.
     */
    public static final class CheckedProgram {
        private final Ast.Program program;
        private final java.util.Map<String, TypeChecker.PublicNominalOrigin> nominalOrigins;
        private final java.util.List<String> warnings;

        private CheckedProgram(TypeChecker.CheckedPublicNominals verified) {
            this.program = verified.program();
            this.nominalOrigins = java.util.Map.copyOf(verified.resolvedNames());
            this.warnings = java.util.List.copyOf(verified.warnings());
        }

        public Ast.Program program() { return program; }
        public java.util.Map<String, TypeChecker.PublicNominalOrigin> nominalOrigins() {
            return nominalOrigins;
        }
        public java.util.List<String> warnings() { return warnings; }
    }

    /** Local, no-import front-end admission with an unforgeable checked token. */
    public static CheckedProgram admitLocal(Ast.Program program) {
        return new CheckedProgram(TypeChecker.checkTypesAndSnapshotPublicNominals(program));
    }

    public static CheckedProgram parseAndAdmitLocal(String source) {
        return admitLocal(Parser.parse(source));
    }

    /**
     * Trusted source-text entry point for the restricted VerifiedScc v0
     * semantic checker. Parsing is deliberately done inside the compiler,
     * before immutable AST preflight, declaration staging and all-unit
     * type/ownership verification. This does not perform runtime linking
     * or grant permission to reuse native compiled objects.
     */
    public static VerifiedSccAdmission.VerifiedGraph parseAndVerifySccSources(
            java.util.Map<String, String> sources,
            java.util.Map<String, ExportInterfaceCodec.Header> environments,
            java.util.Map<String, java.util.Map<String, String>> importOverrides) {
        java.util.Objects.requireNonNull(sources, "source text map");
        java.util.Map<String, String> frozen =
                java.util.Map.copyOf(sources);
        java.util.Map<String, Ast.Program> parsed = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, String> source : frozen.entrySet()) {
            parsed.put(source.getKey(), Parser.parse(source.getValue()));
        }
        return VerifiedSccAdmission.verifyGraph(
                parsed, environments, importOverrides);
    }

    /** Compiler diagnostics are returned explicitly instead of written to shared stderr. */
    public record AnalysisResult(Ast.Program program, java.util.List<String> warnings) {
        public AnalysisResult { warnings = java.util.List.copyOf(warnings); }
    }

    public static AnalysisResult parseAndTypeCheckWithDiagnostics(String source) {
        return analyzeWithDiagnostics(Parser.parse(source));
    }

    public static AnalysisResult analyzeWithDiagnostics(Ast.Program program) {
        TypeChecker.TypeCheckResult checked = TypeChecker.checkTypesWithDiagnostics(program);
        OwnershipChecker.OwnershipCheckResult owned =
                OwnershipChecker.checkWithDiagnostics(checked.program(), checked.shortInferredAliases());
        java.util.List<String> warnings = new java.util.ArrayList<>(checked.warnings());
        warnings.addAll(owned.warnings());
        return new AnalysisResult(checked.program(), warnings);
    }

    /**
     * Experimental AST-backed termination, recursive-work and host-effect warnings.
     * Performs the same type/ownership admission as other compiler entry points.
     * Findings are potential warnings, not proofs of safety or exhaustive coverage.
     */
    public static java.util.List<StaticSafetyAnalyzer.Finding> analyzeStaticSafety(String source) {
        return StaticSafetyAnalyzer.analyze(parseAndTypeCheck(source));
    }

    /** Analysis variant for clients that already have an admitted typed program. */
    public static java.util.List<StaticSafetyAnalyzer.Finding> analyzeStaticSafety(Ast.Program program) {
        return StaticSafetyAnalyzer.analyze(analyze(program));
    }

    /**
     * Experimental source-derived callback parameter may-effect summaries.
     * Direct invocation and escapes are observations, not timing certification;
     * unknown indirect dispatch, FFI and hot reload remain unverified.
     */
    public static java.util.Map<CallbackParameterEffects.Callable,
            CallbackParameterEffects.Summary> analyzeCallbackEffects(String source) {
        return CallbackParameterEffects.infer(parseAndTypeCheck(source));
    }

    /**
     * Opt-in RT primitive subset: perform the full existing type/ownership check
     * before admitting any source-level resource bounds or lowering to Java 8.
     * This is not a verified no-heap runtime or WCET proof. Consumers must run
     * the independent exact-classfile audit and target qualification gates.
     */
    public static RealtimePrimitiveCompiler.Artifact compileRealtimePrimitive(
            String source, String entry, int arity,
            RealtimePrimitiveCompiler.Budget budget, java.nio.file.Path outputDirectory)
            throws java.io.IOException {
        Ast.Program checked = parseAndTypeCheck(source);
        return RealtimePrimitiveCompiler.compile(checked, entry, arity, budget, outputDirectory);
    }

    /**
     * Opt-in compiler-only AOT metadata closure for explicit, public,
     * non-actor, non-generic source classes and closed scalar public fields.
     *
     * Runs the regular parser, type checker and ownership checker first.
     * Returns immutable descriptor bytes, NOT an AttoLang guest value,
     * executable code, GraalVM image, or type_of<T>() intrinsic.
     *
     * Unsupported type shapes, private roots and missing symbols reject.
     */
    public static byte[] compileAotReflectionTableV1(
            String source, String packageIdentityClaim,
            java.util.List<String> explicitQualifiedRoots) {
        Ast.Program checked = parseAndTypeCheck(source);
        return AotReflectionSourceRootsV1.lowerChecked(
                checked, packageIdentityClaim, explicitQualifiedRoots).bytes();
    }

    /**
     * Immutable compiler-side result of an independently parsed, closed
     * type_of<Nominal>() query. No guest runtime lookup or invocation is exposed.
     */
    public record StaticTypeOfQueryV1(
            String qualifiedType, String typeIdHex, byte[] descriptorTable) {
        public StaticTypeOfQueryV1 {
            java.util.Objects.requireNonNull(qualifiedType, "qualified type");
            java.util.Objects.requireNonNull(typeIdHex, "type ID");
            descriptorTable = java.util.Objects.requireNonNull(
                    descriptorTable, "descriptor table").clone();
        }
        @Override public byte[] descriptorTable() { return descriptorTable.clone(); }
    }

    /**
     * Opt-in static type_of<Nominal>() compiler metadata bootstrap.
     *
     * This method checks real source declarations with the production Parser,
     * TypeChecker and OwnershipChecker. The standalone query is parsed as a
     * real generic CallExpr, then bound to a single public class from that
     * checked program through AotReflectionSourceRootsV1. Its name cannot be
     * shadowed by a user-declared same-name callable.
     *
     * The caller's package identity is a CLAIM, not authenticated provenance.
     * A separate build admission gate must bind it to a reviewed manifest,
     * exact source tree and compiler artifact before any parity promotion.
     *
     * THIS DOES NOT make type_of<T>() valid inside an AttoLang guest function,
     * lower guest bytecode, or prove native execution. Those are separate gates.
     */
    public static StaticTypeOfQueryV1 compileStaticTypeOfQueryV1(
            String sourceDeclarations, String packageIdentityClaim,
            String staticQuery) {
        Ast.Program checked = parseAndTypeCheck(sourceDeclarations);
        for (Ast.ModuleDecl module : checked.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl function
                        && function.name().equals("type_of")) {
                    throw new IllegalArgumentException(
                            "static type_of intrinsic conflicts with a user-declared function");
                }
            }
        }
        Ast.TypeRef nominal = Parser.parseStaticTypeOfQueryV1(staticQuery);
        String qualified = "__root__." + nominal.name();
        byte[] encoded = AotReflectionSourceRootsV1.lowerChecked(
                checked, packageIdentityClaim, java.util.List.of(qualified)).bytes();
        AotReflectionTableV1Reader.Table table = AotReflectionTableV1Reader.decode(encoded);
        if (table.types().size() != 1 ||
                !table.types().getFirst().resolvedSymbol().equals(qualified)) {
            throw new IllegalStateException("static type_of descriptor identity mismatch");
        }
        return new StaticTypeOfQueryV1(
                qualified, table.types().getFirst().typeIdHex(), encoded);
    }

    /**
     * Compiler-only typed MIR from the strict single-return descriptor subset.
     * This does not admit type_of<T>() in ordinary guest compilation and does
     * not emit JVM bytecode, native objects or runnable AttoLang binaries.
     */
    public static AotReflectionTypedMirV1.Plan lowerAotReflectionTypedMirV1(
            String guestSource, String packageIdentityClaim) {
        return AotReflectionTypedMirV1.lowerSource(guestSource, packageIdentityClaim);
    }

    /**
     * Compile a bounded JSON/MessagePack scalar decoding schema from the same
     * explicit, source-checked nominal descriptor used by static type_of.
     *
     * Decoding returns immutable scalar slots only: it does NOT construct
     * guest objects, reflect on host classes, or prove Native Image execution.
     * Field aliases/defaults/nested values are rejected until a versioned
     * compiler-generated schema and constructor ABI exist.
     */
    public static AotScalarWireV1.Schema compileAotScalarWireSchemaV1(
            String sourceDeclarations, String packageIdentityClaim,
            String staticTypeQuery) {
        return AotScalarWireV1.fromCheckedQuery(
                compileStaticTypeOfQueryV1(
                        sourceDeclarations, packageIdentityClaim, staticTypeQuery));
    }

    /**
     * Emit a real Java 8 classfile for the explicitly admitted, bounded
     * AttoLang primitive subset. The source profile and ownership pass are
     * enforced BEFORE code generation. This is an executable bytecode build
     * artifact, not a Graal Native Image or no-JIT certificate.
     */
    public static RealtimePrimitiveCompiler.Artifact compileRealtimePrimitiveStrictAtto(
            String source, String entry, int arity,
            RealtimePrimitiveCompiler.Budget budget, java.nio.file.Path outputDirectory)
            throws java.io.IOException {
        Ast.Program checked = parseAndTypeCheckStrictAtto(source);
        return RealtimePrimitiveCompiler.compile(checked, entry, arity, budget, outputDirectory);
    }

    /**
     * Conservative checked-AST actor callback preflight. This proves only
     * scalar syntax/effect exclusion, not actor heap or hard-RT execution.
     * The checked AST is produced here, never supplied by the caller.
     */
    public static RealtimeActorSourceEffects.Report analyzeRealtimeActorCallback(
            String source, String actorName, String callbackName, int arity,
            RealtimeActorSourceEffects.Budget budget) {
        Ast.Program checked = parseAndTypeCheck(source);
        return RealtimeActorSourceEffects.analyzeChecked(
                checked, actorName, callbackName, arity, budget);
    }

    /**
     * Experimental public interface emission. Static analysis and ownership
     * admission are mandatory before extracting metadata. This does not execute
     * guest code, persist a cache, or authorize a decoded external interface.
     */
    public static ExportInterfaceCodec.InterfaceFile emitPublicInterface(
            String source, ExportInterfaceCodec.Header header) {
        return ExportInterfaceCollector.collect(parseAndTypeCheck(source), header);
    }

    /**
     * Parse and type-check the complete source first, then perform closed-world
     * build optimization. Type errors in code that later becomes unreachable
     * are still reported; tree shaking is an optimization, not conditional
     * compilation that hides invalid source.
     */
    // FULL_GUEST_AOT_TODO (platform-conformance #321): This source-graph
    // optimization returns AST/tree-shake metadata, not guest-specific
    // executable methods. Preserve this path for hybrid/interpreter use.
    // A strict AOT path must lower a finite resolved graph (imports, generic
    // specializations, class/actor dispatch, macro output, init/drop and
    // suspension/exception continuations) to executable guest code before
    // native-image, and fail closed on unknown targets with no fallback.
    // ZERO_TRACING_GC_TODO: Native Image of the Truffle evaluator, even with
    // Epsilon and zero observed collections, does not show zero managed
    // allocations or deterministic reclamation of guest graph objects.
    // Every actor-owned native arena needs checked 32-bit region offsets,
    // generation fences and unwind/restart/cancel/FFI pin quiescence proofs.
    public static TreeShaker.Result compileForBuild(String source, BuildOptions options) {
        return TreeShaker.shake(parseAndTypeCheck(source), options);
    }

    /**
     * Trusted compile-only GPU boundary, wired through the normal compiler
     * entry point. This artifact is not an executable GPU capability and the
     * guest parser intentionally continues to reject GPU declarations.
     *
     * The restricted source grammar is independently type/effect checked by
     * AcceleratorSourceLowering (only pure finite f32 operations permitted).
     */
    /** Compile strict checked three-stage source to a typed host graph plan. */
    public static dev.oreslang.runtime.accel.PipelineSourceLowering.Plan
    compilePipelineSource(String source,
            dev.oreslang.runtime.DataOrientedLayout.Plan layout,
            dev.oreslang.runtime.accel.DopKernelIR.GpuTarget target) {
        return Parser.parseTrustedPipelineSource(source, layout, target);
    }

    public static dev.oreslang.runtime.accel.DopKernelIR.OpenClArtifact compileGpuSource(
            String source,
            dev.oreslang.runtime.DataOrientedLayout.Plan layout,
            dev.oreslang.runtime.accel.DopKernelIR.GpuTarget deviceProfile) {
        java.util.Objects.requireNonNull(source, "source");
        java.util.Objects.requireNonNull(layout, "layout");
        java.util.Objects.requireNonNull(deviceProfile, "deviceProfile");
        Ast.GpuF32Decl typed = Parser.parseTrustedGpuDeclaration(source, layout);
        var op = dev.oreslang.runtime.accel.DopKernelIR.Op.valueOf(typed.operation().name());
        var kernel = new dev.oreslang.runtime.accel.DopKernelIR.Kernel(
                layout, dev.oreslang.runtime.accel.DopKernelIR.Element.F32,
                op, typed.scale(), typed.bias());
        return dev.oreslang.runtime.accel.DopKernelIR.lowerOpenCl(kernel, deviceProfile);
    }

    /**
     * Trusted compile-only quantum source to typed OpenQASM3 circuit.
     * Explicit simulator or hardware selection is deferred to the caller;
     * this method never submits an execution job or silently simulates one.
     */
    public static dev.oreslang.runtime.accel.QuantumCircuitIR.Circuit compileQuantumSource(
            String source) {
        java.util.Objects.requireNonNull(source, "source");
        Ast.QuantumCircuitDecl typed = Parser.parseTrustedQuantumDeclaration(source);
        java.util.List<dev.oreslang.runtime.accel.QuantumCircuitIR.Gate> gates
                = new java.util.ArrayList<>(typed.gates().size());
        for (Ast.QuantumGate g : typed.gates()) {
            gates.add(new dev.oreslang.runtime.accel.QuantumCircuitIR.Gate(
                    dev.oreslang.runtime.accel.QuantumCircuitIR.Op.valueOf(g.operation().name()),
                    g.target(), g.control(), g.classicalBit()));
        }
        return new dev.oreslang.runtime.accel.QuantumCircuitIR.Circuit(
                typed.qubits(), typed.classicalBits(), gates);
    }

    /**
     * Performs syntax, type, and language-capability admission without
     * executing guest code.
     */
    public static Ast.Program validateForIsolate(String source, IsolatePolicy policy) {
        Ast.Program program = parseAndTypeCheck(source);
        CapabilityChecker.check(program, policy);
        return program;
    }
}
