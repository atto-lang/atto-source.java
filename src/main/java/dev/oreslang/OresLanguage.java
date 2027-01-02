package dev.oreslang;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.Option;
import org.graalvm.options.OptionCategory;
import org.graalvm.options.OptionDescriptors;
import org.graalvm.options.OptionKey;
import org.graalvm.options.OptionStability;
import dev.oreslang.runtime.SourceCooperationQuantum;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.TruffleLanguage;
import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.nodes.OresEvalRootNode;
import dev.oreslang.runtime.AttoCheckedI64Profile;
import dev.oreslang.runtime.CheckedLinkedImportAdmission;
import dev.oreslang.nodes.OresInteropRootNode;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.AsyncRuntime;
import dev.oreslang.runtime.OresContext;
import dev.oreslang.runtime.OresScheduler;
import org.graalvm.polyglot.SandboxPolicy;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

@TruffleLanguage.Registration(
        id = OresLanguage.ID,
        name = "AttoLang",
        version = "0.1.0",
        defaultMimeType = OresLanguage.MIME_TYPE,
        characterMimeTypes = OresLanguage.MIME_TYPE,
        contextPolicy = TruffleLanguage.ContextPolicy.EXCLUSIVE,
        sandbox = SandboxPolicy.UNTRUSTED,
        website = "https://github.com/ores-truffle-oreslang/oreslang-source.java")
public final class OresLanguage extends TruffleLanguage<OresContext> {
    public static final String ID = "ores";
    public static final String MIME_TYPE = "application/x-oreslang";

    /*
     * LinkedProgramRunner has already run the cross-unit TypeChecker and
     * OwnershipChecker with imported class signatures. Re-parsing that source
     * through the standalone front end would lose AST-identity proof metadata
     * such as CheckedClassView/CheckedStructuralFieldDomain and cannot recover
     * imported class layouts. This one-shot, thread-confined lease lets the
     * trusted host hand the exact checked AST to Truffle's parse boundary.
     */
    private static final ThreadLocal<PrecheckedProgramLease> PRECHECKED_PROGRAM =
            new ThreadLocal<>();

    private static final class PrecheckedProgramLease {
        private final String codeUnitId;
        private final String sourceText;
        private final Ast.Program program;
        private final boolean verifiedLinkedImports;
        private dev.oreslang.types.TypeChecker.BufferedStdioParkingProof bufferedStdioProof;
        private boolean consumed;

        private PrecheckedProgramLease(
                String codeUnitId,
                String sourceText,
                Ast.Program program, boolean verifiedLinkedImports) {
            this.codeUnitId = codeUnitId;
            this.sourceText = sourceText;
            this.program = program;
            this.verifiedLinkedImports = verifiedLinkedImports;
        }
    }

    public static final class PrecheckedProgramScope implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private final PrecheckedProgramLease lease;
        private boolean closed;

        private PrecheckedProgramScope(PrecheckedProgramLease lease) {
            this.lease = lease;
        }

        @Override
        public void close() {
            if (closed) return;
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException(
                        "prechecked Oreslang program lease must close on its owning thread");
            }
            if (PRECHECKED_PROGRAM.get() != lease) {
                throw new IllegalStateException(
                        "prechecked Oreslang program lease ownership changed before scope close");
            }
            PRECHECKED_PROGRAM.remove();
            closed = true;
        }
    }

    /**
     * Trusted-host bridge for a single synchronous Polyglot Context.parse-style
     * operation. The language parse boundary consumes the lease exactly once
     * and requires exact code-unit identity and exact source text.
     */
    public static PrecheckedProgramScope openPrecheckedProgram(
            String codeUnitId,
            String sourceText,
            Ast.Program program) {
        return openPrecheckedProgram(codeUnitId, sourceText, program, false);
    }

    /** Host-only, one-shot qualification of a closed source subset; no guest option. */
    public static PrecheckedProgramScope openClosedBufferedStdio(String codeUnitId, String sourceText) {
        var proof = dev.oreslang.types.TypeChecker.checkClosedBufferedStdio(
                dev.oreslang.parser.Parser.parse(sourceText),
                AttoCheckedI64Profile.select(sourceText, codeUnitId));
        PrecheckedProgramScope scope = openPrecheckedProgram(codeUnitId, sourceText, proof.program(), false);
        scope.lease.bufferedStdioProof = proof;
        return scope;
    }

    /** Only the resolved host linker can mint this evidence; a raw AST lease is insufficient. */
    public static PrecheckedProgramScope openCheckedLinkedProgram(CheckedLinkedImportAdmission admission) {
        java.util.Objects.requireNonNull(admission, "checked linked admission");
        var unit = admission.unit();
        return openCheckedCompiledUnit(unit, true);
    }

    /** A normal source-linked .atto entry with verified output sites may not
     * need the extra checked-import spelling admission. It still needs its
     * exact uncached AST-identity parking proof. */
    public static PrecheckedProgramScope openLinkedBufferedStdioProgram(
            dev.oreslang.compiler.IncrementalCompiler.CompiledUnit unit) {
        java.util.Objects.requireNonNull(unit, "checked unit");
        if (unit.bufferedStdioProof() == null)
            throw new IllegalArgumentException("linked buffered stdio proof required");
        return openCheckedCompiledUnit(unit, false);
    }

    private static PrecheckedProgramScope openCheckedCompiledUnit(
            dev.oreslang.compiler.IncrementalCompiler.CompiledUnit unit, boolean verifiedLinkedImports) {
        PrecheckedProgramScope scope = openPrecheckedProgram(
                unit.unitId(), unit.sourceText(), unit.program(), verifiedLinkedImports);
        scope.lease.bufferedStdioProof = unit.bufferedStdioProof();
        return scope;
    }

    private static PrecheckedProgramScope openPrecheckedProgram(
            String codeUnitId, String sourceText, Ast.Program program, boolean verifiedLinkedImports) {
        java.util.Objects.requireNonNull(codeUnitId, "code unit id");
        java.util.Objects.requireNonNull(sourceText, "source text");
        java.util.Objects.requireNonNull(program, "prechecked program");
        if (codeUnitId.isBlank()) {
            throw new IllegalArgumentException("prechecked code unit id cannot be blank");
        }
        if (PRECHECKED_PROGRAM.get() != null) {
            throw new IllegalStateException(
                    "nested prechecked Oreslang program leases are not supported");
        }
        PrecheckedProgramLease lease = new PrecheckedProgramLease(
                codeUnitId, sourceText, program, verifiedLinkedImports);
        PRECHECKED_PROGRAM.set(lease);
        return new PrecheckedProgramScope(lease);
    }

    static Ast.Program consumePrecheckedProgram(
            String codeUnitId,
            String sourceText) {
        PrecheckedProgramLease lease = PRECHECKED_PROGRAM.get();
        if (lease == null) return null;
        if (lease.consumed) {
            throw new IllegalStateException(
                    "prechecked Oreslang program lease was already consumed");
        }

        // A mismatched parse request is terminal for this one-shot lease.
        // Mark it consumed before checking identity/content so trusted host
        // code cannot retry the same checked AST against a different source.
        lease.consumed = true;
        if (!lease.codeUnitId.equals(codeUnitId)
                || !lease.sourceText.equals(sourceText)) {
            throw new IllegalStateException(
                    "prechecked Oreslang program lease does not match parsed source identity/content");
        }
        return lease.program;
    }

    @Option(name = "SourceQuantumBackedges", help = "Soft source-task backedge threshold (128..65536; default 512).",
            category = OptionCategory.EXPERT, stability = OptionStability.EXPERIMENTAL,
            sandbox = SandboxPolicy.TRUSTED)
    static final OptionKey<Integer> SourceQuantumBackedges =
            new OptionKey<>(SourceCooperationQuantum.MAX_BACKEDGES_PER_DISPATCH);

    @Option(name = "SourceQuantumNanos", help = "Positive soft source-task dispatch duration in nanoseconds (default 2000000).",
            category = OptionCategory.EXPERT, stability = OptionStability.EXPERIMENTAL,
            sandbox = SandboxPolicy.TRUSTED)
    static final OptionKey<Long> SourceQuantumNanos =
            new OptionKey<>(SourceCooperationQuantum.SOFT_DISPATCH_QUANTUM_NANOS);

    @Override
    protected OptionDescriptors getOptionDescriptors() {
        return new OresLanguageOptionDescriptors();
    }

    @Override
    protected OresContext createContext(Env env) {
        return new OresContext(this, env, env.getOptions().get(SourceQuantumBackedges),
                env.getOptions().get(SourceQuantumNanos));
    }

    /**
     * Host-owned actor dispatcher and async workers may enter the context.
     * Guest source still has no raw thread-creation authority; that remains controlled by
     * IsolatePolicy and the Polyglot Context builder.
     *
     * Strict/adversarial contexts serialize actor guest turns in OresContext.
     * Non-adversarial contexts may execute independent actor turns concurrently.
     */
    @Override
    protected boolean isThreadAccessAllowed(Thread thread, boolean singleThreaded) {
        return singleThreaded
                || dev.oreslang.runtime.HotReloadManager.isManagedEntryThread(thread)
                || ActorRuntime.isActorCarrierThread()
                || AsyncRuntime.isAsyncCarrierThread()
                || OresScheduler.isSchedulerCarrierThread()
                || dev.oreslang.runtime.SourceActorControlV1.isControlThread(thread)
                || dev.oreslang.runtime.NativeThreads.onGuestThread();
    }

    @Override
    protected void initializeMultiThreading(OresContext context) {
        // All mutable language state used by actor turns is context-owned,
        // actor-owned, immutable, or explicitly synchronized.
    }

    @Override
    protected void disposeContext(OresContext context) {
        context.close();
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        var source = request.getSource();
        String text = source.getCharacters().toString();
        String codeUnitId = source.getPath();
        if (codeUnitId == null || codeUnitId.isBlank()) {
            codeUnitId = source.getName();
        } else {
            try {
                codeUnitId = Path.of(codeUnitId).toAbsolutePath().normalize().toString().replace('\\', '/');
            } catch (InvalidPathException invalidPath) {
                throw new IllegalArgumentException("invalid Oreslang source path identity", invalidPath);
            }
        }
        if (codeUnitId == null || codeUnitId.isBlank()) codeUnitId = "<anonymous>";

        // Source profile selection precedes parsing, even for prechecked AST leases:
        // a host may not quietly ignore a malformed or duplicated directive.
        boolean checkedI64 = AttoCheckedI64Profile.select(text, codeUnitId);
        Ast.Program program = consumePrecheckedProgram(codeUnitId, text);
        // Only a successfully consumed exact identity/text lease may authorize a resolved graph.
        boolean verifiedLinkedImports = program != null && PRECHECKED_PROGRAM.get().verifiedLinkedImports;
        if (program == null) {
            program = OresCompiler.parseAndTypeCheckNumericProfile(text, checkedI64, codeUnitId);
        }
        // `use default namespace(n);` names the last n folders of this unit.
        program = dev.oreslang.compiler.PackageLayout.NONE.withEffectiveNamespace(codeUnitId, program);
        // No mixed-profile call graph: an unchecked imported callee could wrap
        // inside a checked caller until the linker proves transitive profile
        // compatibility over every source unit and pinned compiled interface.
        // Compiler-owned core/alloc/std units and explicit .atto files are
        // themselves checked-i64 .atto units, so the call graph stays in one
        // profile. A java: host class holds no Atto arithmetic and is governed
        // by the host-interop capability and member manifest. Anything else
        // (legacy .ores, Java source islands, packages) still fails.
        if (checkedI64 && !verifiedLinkedImports && program.imports().stream().anyMatch(imported ->
                !dev.oreslang.stdlib.CoreLibrarySources.isCompilerOwnedAttoImport(imported.path())
                        && !imported.path().startsWith("java:")
                        && !imported.path().endsWith(".atto"))) {
            throw new IllegalArgumentException(
                    "ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED: imports require profile-checked linking");
        }
        var stdioProof = PRECHECKED_PROGRAM.get() == null ? null : PRECHECKED_PROGRAM.get().bufferedStdioProof;
        // A host lease is not part of Truffle's source cache key. Never allow
        // this experimental authority to install a reusable cached target.
        if (stdioProof != null && source.isCached()) {
            throw new IllegalArgumentException("closed buffered stdio requires uncached source");
        }
        RootCallTarget evaluator = new OresEvalRootNode(this, program, codeUnitId, checkedI64, stdioProof)
                .getCallTarget();
        return new OresInteropRootNode(this, evaluator, codeUnitId, source).getCallTarget();
    }
}
