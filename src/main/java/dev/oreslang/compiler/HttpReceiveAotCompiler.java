package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.SharedCodeImageStore;
import dev.oreslang.runtime.SealedScalarState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed, statically dispatched HTTP receive classfile lowering.
 * The production source graph is checked first. Checked scalar/nominal
 * values, scoped actor state, HTTP operations and bounded control flow are
 * lowered to a scheduler Task with
 * explicit resume labels. No guest parser, AST evaluator, or runtime
 * compiler is needed by the generated class. Whole-program AOT linking and
 * native-image execution are separate from this classfile stage.
 */
public final class HttpReceiveAotCompiler {
    private static final String GENERATED_PACKAGE = "dev.oreslang.generated";
    private static final String PREFIX = "ATTO_HTTP_RECEIVE_AOT: ";
    private static final int MAX_STATEMENTS = 64;
    private static final int MAX_HELPERS = 32;

    private enum Kind {
        TEXT("String"), INT("long"), BOOL("boolean"), EXCHANGE("NativeHttp.Exchange"),
        BODY("OresFuture<Object>"), RESPONSE("OresFuture<Object>"), IO("OresFuture<Object>"),
        CHUNK_READ("OresFuture<Object>"), CHUNK("java.util.List<?>"), OPTION_INT("java.util.OptionalLong"),
        // Origin client values, and what `trap!` yields for each payload.
        ORIGIN_READY("OresFuture<Object>"), ORIGIN("OriginClient.Response"), ORIGIN_BODY("OriginClient.Body"),
        HEADERS("java.util.List<java.util.List<String>>"), TEXTS("java.util.List<String>"), INTS("CompiledIntArray"),
        RESULT_VOID("CompiledResult"), RESULT_TEXT("CompiledResult"), RESULT_CHUNK("CompiledResult"),
        RESULT_ORIGIN("CompiledResult"), RESULT_BODY("CompiledResult"),
        NOMINAL(null), VOID("void");
        final String javaType;
        Kind(String javaType) { this.javaType = javaType; }
        boolean future() { return this == BODY || this == RESPONSE || this == IO || this == CHUNK_READ || this == ORIGIN_READY; }
        /** The payload of a `trap!` result, or null for any other kind. */
        Kind payload() {
            return switch (this) {
                case RESULT_VOID -> VOID;
                case RESULT_TEXT -> TEXT;
                case RESULT_CHUNK -> CHUNK;
                case RESULT_ORIGIN -> ORIGIN;
                case RESULT_BODY -> ORIGIN_BODY;
                default -> null;
            };
        }
        Kind trapped() {
            for (Kind result : values()) if (result.payload() == this) return result;
            throw unsupported("trap! of this value");
        }
        boolean affine() { return this == EXCHANGE || this == CHUNK || this == ORIGIN || this == ORIGIN_BODY
                || this == INTS || this == HEADERS || this == TEXTS || payload() != null || future(); }
        boolean reference() { return affine() || this == TEXT || this == NOMINAL || this == OPTION_INT; }
    }
    private record Local(Kind kind, String javaName, StaticNominalAotCompiler.NominalAbi nominal) {
        String javaType() { return nominal == null ? kind.javaType : nominal.javaType(); }
    }
    private record Expr(Kind kind, String java, List<String> after, StaticNominalAotCompiler.NominalAbi nominal) {
        Expr(Kind kind, String java, List<String> after) { this(kind, java, after, null); }
    }
    private record UnitModule(String unit, Ast.ModuleDecl module) { }
    private record Helper(UnitModule owner, Ast.FunctionDecl fn) { }
    private record Terminal(Helper helper, StaticNominalAotCompiler.NominalAbi nominal) { }
    private record Flow(Map<String, Local> locals, Set<String> moved, boolean claimed, boolean ended) { }
    private record Loop(Flow entry, int head, int exit, List<Flow> breaks) { }

    public record Generated(String javaSource, String binaryName, String actorName,
                            String entrySourceDigest, Map<String, String> sourceDigests,
                            int suspensionCount, int helperCount,
                            Ast.Program checkedEntry, Map<String, String> linkedJavaSources) {
        public Generated {
            sourceDigests = Map.copyOf(sourceDigests);
            linkedJavaSources = Map.copyOf(linkedJavaSources);
        }
        /** Host build/link metadata only. Does not publish or evaluate guest code. */
        public SharedCodeImageStore.CodeImage publishImage(SharedCodeImageStore store, String id) {
            return store.publish(id, checkedEntry);
        }
    }

    public static Generated generate(Path entry, String actorName,
                                     Map<String, String> environment) throws IOException {
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        String id = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var unit = graph.build().units().get(id);
        if (unit == null) throw unsupported("missing checked entry unit");
        return new HttpReceiveAotCompiler(graph).generate(id, actorName);
    }

    static Generated generateLinked(LinkedProgramRunner.StaticSourceGraph graph, String unit, String actorName) {
        return new HttpReceiveAotCompiler(graph).generate(unit, actorName);
    }

    /** Emit verified Java source and classfiles using build-time javac only. */
    public static Generated compile(Path entry, String actorName, Map<String, String> environment,
                                    Path output) throws IOException {
        Generated generated = generate(entry, actorName, environment);
        Map<String, String> sources = new LinkedHashMap<>(generated.linkedJavaSources());
        sources.put(generated.binaryName(), generated.javaSource());
        StaticJavaAotSupport.compile(sources, output);
        return generated;
    }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final Map<Terminal, String> helperNames = new LinkedHashMap<>();
    private final Set<Terminal> activeHelpers = new HashSet<>();
    private final Map<Helper, StaticNominalAotCompiler.Generated> pureHelpers = new LinkedHashMap<>();
    private final StringBuilder helperCode = new StringBuilder();
    private final Map<String, String> digests = new LinkedHashMap<>();

    private HttpReceiveAotCompiler(LinkedProgramRunner.StaticSourceGraph graph) { this.graph = graph; }

    private Generated generate(String unit, String actorName) {
        var checked = graph.build().units().get(unit);
        List<UnitModule> owners = checked.program().modules().stream()
                .filter(m -> m.declarations().stream().anyMatch(d -> d instanceof Ast.ClassDecl c
                        && c.name().equals(actorName))).map(m -> new UnitModule(unit, m)).toList();
        if (owners.size() != 1) throw unsupported("actor identity is missing or ambiguous");
        UnitModule owner = owners.getFirst();
        var matching = owner.module().declarations().stream().filter(d -> d instanceof Ast.ClassDecl c
                && c.name().equals(actorName)).map(d -> (Ast.ClassDecl) d).toList();
        if (matching.size() != 1) throw unsupported("ambiguous actor declaration");
        Ast.ClassDecl actor = matching.getFirst();
        if (actor.actorConcurrency().unaryHttp()) {
            if (shadowsHttp(owner)) throw unsupported("ambiguous builtin HTTP binding");
            return HttpUnaryAotCompiler.generate(graph, unit, actor);
        }
        boolean sealed = !actor.sealedStateFields().isEmpty();
        if (sealed) SealedScalarState.validateActor(actor);
        if (!(actor.actorKind() == Ast.ActorKind.SHARED || actor.actorKind() == Ast.ActorKind.PRIVATE)
                || actor.isAbstract() || actor.constructor() != null || !actor.fields().isEmpty()
                || !actor.parents().isEmpty()
                || !actor.interfaces().isEmpty() || !actor.genericParameters().isEmpty()
                || !actor.annotations().isEmpty() || actor.actorMessageContract().declared()
                || actor.actorConcurrency().transport() != Ast.ActorTransport.GENERIC
                || actor.actorConcurrency().messageConcurrency() != 1
                || actor.actorConcurrency().requestConcurrency() != 1
                || actor.methods().size() > MAX_HELPERS) throw unsupported("unsupported actor declaration");
        var receives = actor.methods().stream().filter(m -> m.name().equals("receive")).toList();
        if (receives.size() != 1) throw unsupported("missing or ambiguous receive");
        Ast.MethodDecl method = receives.getFirst();
        if (!method.name().equals("receive") || method.isStatic() || method.isAbstract()
                || method.async() || method.critical() || method.structural()
                || method.explicitReceiverType() != null || !method.genericParameters().isEmpty()
                || !stateAnnotations(method, sealed) || !method.effects().equals(Ast.EffectSpec.none())
                || !type(method.returnType(), "void") || method.parameters().size() != 1
                || method.parameters().stream().anyMatch(p -> p.structural() || p.mutable() || p.consuming())
                || !type(method.parameters().getFirst().type(), "ActorMail", "String"))
            throw unsupported("expected receive(ActorMail<String>) returning void");
        if (shadowsHttp(owner) || method.parameters().getFirst().name().equals("http")
                || method.parameters().getFirst().name().equals("self"))
            throw unsupported("ambiguous builtin HTTP binding");
        addDigest(unit);
        Frame frame = new Frame(owner, method.parameters().getFirst().name(), true);
        if (sealed) frame.sealedActor = actor;
        String startup = "";
        boolean hasStartup = false;
        for (Ast.MethodDecl member : actor.methods()) {
            if (member == method) continue;
            if (member.name().equals("on_start") && !hasStartup) {
                if (member.suspends()) throw unsupported("an on_start that waits");
                Frame init = new Frame(owner, "", false);
                if (sealed) init.sealedActor = actor;
                init.startup(member);
                startup = init.code.toString();
                hasStartup = true;
            } else frame.addCooperativeMember(member);
        }
        int pc = frame.receive(method.body());
        if (!method.suspends() && pc != 0) throw unsupported("synchronous receive cannot park");
        String actorKind = actor.actorKind().name();
        String actorLiteral = quote(actorName);
        boolean serial = actor.actorConcurrency().serialReceive();
        // The class name covers the generated semantics and all exact checked
        // units, so different actors can be linked in one static application.
        Map<String, String> checkedDigests = new java.util.TreeMap<>();
        graph.build().units().forEach((id, checkedUnit) -> checkedDigests.put(id, checkedUnit.sourceDigest()));
        String template = """
                package %s;
                import dev.oreslang.runtime.*;
                public final class %s implements ActorRuntime.ActorCodeExecutor {
                    private final SharedCodeImageStore.CodeImage image;
                    private final NativeHttp http;
                    public %s(SharedCodeImageStore.CodeImage image, NativeHttp http) {
                        this.image = java.util.Objects.requireNonNull(image);
                        this.http = java.util.Objects.requireNonNull(http);
                    }
                    /** Trusted static launcher entry; no source program or AST is installed. */
                    public static ActorRuntime.ActorCodeExecutor install(SharedCodeImageStore store, NativeHttp http) {
                        return new %s(store.publishCompiled(%s.class.getName(), "%s"), http);
                    }
                    private static void panic(String message) { throw new CompiledPanic(message); }
                    private static long unwrapInt(java.util.OptionalLong value) {
                        if (value.isEmpty()) throw GuestOrdinaryThrow.signal(GuestErrorValue.optionUnwrap());
                        return value.getAsLong();
                    }
                    @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                    private record State(ActorRuntime.ActorId ownerActorId%s)
                            implements ActorRuntime.ActorOwnedGuestState {
                        @Override public boolean serialReceive() { return %s; }
                        @Override public boolean reentrantSourceReceive() { return %s; }%s
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                            ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || context.kind() != ActorRuntime.ActorKind.%s
                                || context.codeImage().orElse(null) != image)
                            throw new SecurityException("compiled HTTP actor identity mismatch");
                        %s
                    }
                    @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState raw,
                            ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || !(raw instanceof State state)
                                || !state.ownerActorId().equals(context.self().id())
                                || !mail.recipient().equals(context.self().id())
                                || !(mail.value() instanceof String token))
                            throw new SecurityException("compiled HTTP actor receive authority mismatch");
                        ActorRuntime runtime = context.runtime();
                        var result = runtime.startActorReceiveTask(new Receive(http, runtime, token%s));
                        runtime.ownCurrentActorFuture(result);
                        runtime.suspendCurrentUserMailboxUntil(result);
                    }
                    private static final class Receive implements OresScheduler.CleanupAwareTask<Object> {
                        private final NativeHttp http;
                        private final ActorRuntime runtime;
                        private String token;%s
                        private int pc;
                        private boolean trapping;
                        private final int logicalQuota = LogicalStackQuota.heapCallQuota();
                        private final int logicalDepth = LogicalStackQuota.chargeHeapCall();
                        private final TaskContext taskContext = TaskContext.current();
                        Receive(NativeHttp http, ActorRuntime runtime, String token%s) {%s
                            this.http = http; this.runtime = runtime; this.token = token;
                        }
                %s
                        @Override public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) throws Exception {
                            var previous = TaskContext.install(taskContext);
                            var quota = LogicalStackQuota.enterHeapTurn(logicalDepth, logicalQuota);
                            try {
                                return resumeTurn(resume);
                            } catch (Exception | Error failure) {
                                retireFrame();
                                throw failure;
                            } finally {
                                LogicalStackQuota.exitHeapTurn(quota);
                                TaskContext.install(previous);
                            }
                        }
                        private void retireFrame() {
                            token = null;
                %s
                            pc = -1;
                        }
                        private OresScheduler.Step<Object> resumeTurn(OresScheduler.Resume resume) throws Exception {
                            if (OresScheduler.cancellationCleanupTurn()) {
                                retireFrame();
                                return OresScheduler.done(null);
                            }
                            boolean trapped = trapping;
                            trapping = false;
                            if (resume.failure() != null && !trapped) {
                                Throwable failure = OresFuture.unwrap(resume.failure());
                                if (failure instanceof Exception exception) throw exception;
                                if (failure instanceof Error error) throw error;
                                throw new IllegalStateException("compiled HTTP receive failed", failure);
                            }
                            if (resume.initial() != (pc == 0))
                                throw new IllegalStateException("compiled HTTP continuation phase mismatch");
                            while (true) {
                                switch (pc) {
                %s
                                    default: throw new IllegalStateException("compiled HTTP continuation already retired");
                                }
                            }
                        }
                    }
                %s
                }
                """;
        String stateComponent = sealed ? ", CompiledScalarState state" : "";
        String stateMethods = sealed ? "\n        @Override public CompiledScalarState compiledScalarState() { return state; }\n"
                + "        @Override public void releaseState() { state.close(); }" : "";
        String initialize = sealed ? stateInitialization(actor, serial) + "\n        try {\n" + startup
                + "\n            return new State(context.self().id(), state);\n"
                + "        } catch (RuntimeException | Error failure) { state.close(); throw failure; }"
                : startup + "return new State(context.self().id());";
        String hooks = upgradeHooks(actor, "String", "void");
        String identity = NamespaceArtifactIdentity.sourceDigest(actorName + template + initialize + hooks
                + checkedDigests.values().stream().sorted().toList() + frame.code.toString() + helperCode);
        String className = "HttpReceive_" + identity;
        String code = template.formatted(GENERATED_PACKAGE, className, className, className, className, identity,
                stateComponent, serial, !serial, stateMethods, actorLiteral, actorKind, initialize, actorLiteral,
                sealed ? ", state.state()" : "", sealed ? "\n        private final CompiledScalarState state;" : "",
                stateComponent, sealed ? "\n            this.state = state;" : "", frame.fields, frame.cleanup,
                frame.code, helperCode + hooks.replace(CODE_PLACEHOLDER, identity));
        Map<String, String> linked = new LinkedHashMap<>();
        pureHelpers.values().forEach(p -> linked.put(p.binaryName(), p.javaSource()));
        return new Generated(code, GENERATED_PACKAGE + "." + className, actorName, checked.sourceDigest(), digests, pc,
                helperNames.size() + pureHelpers.size(), checked.program(), linked);
    }

    private static boolean stateAnnotations(Ast.MethodDecl method, boolean sealed) {
        return method.annotations().stream().allMatch(a -> sealed && a.arguments().isEmpty()
                && Set.of(SealedScalarState.READ_AUTHORITY, SealedScalarState.WRITE_AUTHORITY).contains(a.name()));
    }

    static final String CODE_PLACEHOLDER = "@ATTO_CODE_SHA256@";

    /**
     * Emit the hot-upgrade methods of a compiled actor. Everything is a build-time
     * constant, so an upgrade needs neither source nor an interpreter. The caller
     * replaces {@link #CODE_PLACEHOLDER} with the class digest.
     */
    static String upgradeHooks(Ast.ClassDecl actor, String messageType, String resultType) {
        if (!actor.migrations().isEmpty()) throw unsupported("upgrade blocks of " + actor.name());
        return upgradeHooks(actor, messageType, resultType, List.of());
    }

    /** @param computed the Java cases that give each field which a block computes, as {@code "INDEX FIELD" -> value;} over {@code from} */
    static String upgradeHooks(Ast.ClassDecl actor, String messageType, String resultType, List<String> computed) {
        boolean stateful = !actor.sealedStateFields().isEmpty();
        String fields = actor.sealedStateFields().stream().map(field ->
                "new CompiledActorUpgradeV1.Field(" + quote(field.name()) + ", " + quote(scalarType(field)) + ", "
                        + field.rebindable() + ", " + scalarLiteral(field) + ")")
                .collect(java.util.stream.Collectors.joining(", "));
        String blocks = actor.migrations().stream().map(block -> "new CompiledActorUpgradeV1.Block(" + block.reverse() + ", java.util.List.of("
                + block.header().stream().map(field -> "java.util.Map.entry(" + quote(field.name()) + ", " + quote(field.type()) + ")")
                        .collect(java.util.stream.Collectors.joining(", "))
                + "), java.util.Set.of(" + quoted(block.computed()) + "), java.util.Set.of(" + quoted(block.dropped()) + "))")
                .collect(java.util.stream.Collectors.joining(", "));
        String rebuild = stateful
                ? "return new State(context.self().id(), UPGRADE.%s);"
                : "UPGRADE.%s; return new State(context.self().id());";
        return """

                    private static final CompiledActorUpgradeV1 UPGRADE = new CompiledActorUpgradeV1(
                            %s, "%s", ActorRuntime.ActorKind.%s, %s, %s, %s, %s, java.util.List.of(%s), java.util.List.of(%s));
                    private Object computed(int block, String field, java.util.Map<String, Object> from) {
                        %s
                    }
                    @Override public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String type) {
                        return UPGRADE.identity(type);
                    }
                    @Override public ActorRuntime.CrossBackendImageIds crossBackendImageIds(String type) {
                        return UPGRADE.crossBackendIds(type);
                    }
                    @Override public byte[] snapshotActorState(String type,
                            ActorRuntime.ActorOwnedGuestState raw, ActorRuntime.ActorContext<Object> context) {
                        if (!(raw instanceof State state))
                            throw new SecurityException("compiled actor checkpoint state mismatch");
                        return UPGRADE.snapshot(type, image, state, %s, context);
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState restoreActorState(String type,
                            byte[] snapshot, ActorRuntime.ActorContext<Object> context) {
                        %s
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState migrateActorState(String type,
                            String fromDescriptor, byte[] snapshot, ActorRuntime.ActorContext<Object> context) {
                        %s
                    }
                    @Override public byte[] downgradeActorState(String type,
                            String toDescriptor, byte[] snapshot, ActorRuntime.ActorContext<Object> context) {
                        return UPGRADE.downgrade(type, image, toDescriptor, snapshot, this::computed, context);
                    }
                """.formatted(quote(actor.name()), CODE_PLACEHOLDER, actor.actorKind().name(),
                actor.actorConcurrency().serialReceive(), actor.actorConcurrency().unaryHttp(),
                quote(messageType), quote(resultType), fields, blocks, computed.isEmpty() ? NO_ASSIGNMENT
                        : "return switch (block + \" \" + field) {\n" + String.join("\n", computed) + "\ndefault -> " + NO_ASSIGNMENT + "\n};", stateful ? "state.state()" : "null",
                rebuild.formatted("restore(type, image, snapshot, context)"),
                rebuild.formatted("migrate(type, image, fromDescriptor, snapshot, this::computed, context)"));
    }

    private static final String NO_ASSIGNMENT = "throw new IllegalStateException(\"no such assignment\");";

    private static String quoted(List<String> names) {
        return names.stream().map(StaticJavaAotSupport::quote).collect(java.util.stream.Collectors.joining(", "));
    }

    private static String scalarType(Ast.ProtectedStateField field) {
        if (type(field.type(), "int")) return "int";
        if (type(field.type(), "bool")) return "bool";
        if (type(field.type(), "String") || type(field.type(), "string")) return "String";
        throw unsupported("only compiler-verified scalar state is admitted");
    }

    private static String scalarLiteral(Ast.ProtectedStateField field) {
        if (!(field.initializer() instanceof Ast.LiteralExpr literal)) throw unsupported("sealed scalar initializer");
        return switch (scalarType(field)) {
            case "int" -> { if (literal.value() instanceof Long number) yield number + "L"; throw unsupported("sealed scalar initializer"); }
            case "bool" -> { if (literal.value() instanceof Boolean flag) yield flag.toString(); throw unsupported("sealed scalar initializer"); }
            default -> { if (literal.value() instanceof String text) yield quote(text); throw unsupported("sealed scalar initializer"); }
        };
    }

    private static String stateInitialization(Ast.ClassDecl actor, boolean serial) {
        return "CompiledScalarState state = " + allocation(actor, serial) + ";";
    }

    /** The Java expression that makes the first state of an actor from its literals. */
    static String allocation(Ast.ClassDecl actor, boolean serial) {
        List<String> entries = new ArrayList<>(), immutable = new ArrayList<>();
        for (Ast.ProtectedStateField field : actor.sealedStateFields()) {
            entries.add("java.util.Map.entry(" + quote(field.name()) + ", " + scalarLiteral(field) + ")");
            if (!field.rebindable()) immutable.add(quote(field.name()));
        }
        return "CompiledScalarState.allocate(image, type, java.util.Map.ofEntries("
                + String.join(", ", entries) + "), java.util.Set.of(" + String.join(", ", immutable) + "), " + serial + ")";
    }

    private boolean preludeError(UnitModule owner) {
        if (shadowsBuiltin(owner, "Error")) return false;
        var matches = graph.build().units().get(owner.unit).program().modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof Ast.ClassDecl c && c.name().equals("Error"))
                .map(declaration -> (Ast.ClassDecl) declaration).toList();
        return matches.size() == 1 && dev.oreslang.types.TypeChecker.isPreludeClass(matches.getFirst());
    }

    private boolean shadowsHttp(UnitModule owner) { return shadowsBuiltin(owner, "http"); }

    private boolean shadowsBuiltin(UnitModule owner, String builtin) {
        Ast.Program program = graph.build().units().get(owner.unit).program();
        boolean imported = program.imports().stream().anyMatch(i -> i.wildcard()
                || builtin.equals(i.namespace())
                || i.names().stream().anyMatch(n -> builtin.equals(ImportRules.localName(i, n))));
        return imported || builtin.equals(program.namespace()) || program.modules().stream().anyMatch(m -> m.name().equals(builtin)
                || m.declarations().stream().anyMatch(d -> d instanceof Ast.FieldDecl f && f.name().equals(builtin)
                        || d instanceof Ast.FunctionDecl fn && fn.name().equals(builtin)
                        || d instanceof Ast.ClassDecl c && c.name().equals(builtin)
                            && !(builtin.equals("Error") && dev.oreslang.types.TypeChecker.isPreludeClass(c))));
    }

    private void addDigest(String unit) {
        digests.put(unit, graph.build().units().get(unit).sourceDigest());
    }

    private final class Frame {
        final UnitModule owner;
        final String mail;
        final boolean receiving;
        Ast.ClassDecl sealedActor;
        final Map<String, Local> locals = new LinkedHashMap<>();
        final Set<String> moved = new HashSet<>();
        final Map<String, Expr> cooperativeMembers = new LinkedHashMap<>();
        final StringBuilder fields = new StringBuilder(), cleanup = new StringBuilder(), code = new StringBuilder();
        int nextLocal;
        int nextPc;
        int suspensions;
        int emittedStatements;
        boolean claimed;
        boolean ended;
        /** Inside `trap!` the exchange stays usable: the operation may fail before it responds. */
        boolean trapping;

        Frame(UnitModule owner, String mail, boolean receiving) {
            this.owner = owner; this.mail = mail; this.receiving = receiving;
        }
        void startup(Ast.MethodDecl method) {
            if (method.isStatic() || method.isAbstract() || method.async() || method.suspends()
                    || method.critical() || method.structural() || method.explicitReceiverType() != null
                    || !method.genericParameters().isEmpty() || !method.parameters().isEmpty()
                    || !stateAnnotations(method, sealedActor != null) || !method.effects().equals(Ast.EffectSpec.none())
                    || !type(method.returnType(), "void") || method.body().size() > MAX_STATEMENTS)
                throw unsupported("unsupported sealed lifecycle method");
            for (Ast.Stmt stmt : method.body()) {
                if (stmt instanceof Ast.BindingStmt binding && binding.kind() != Ast.BindingKind.LET
                        && binding.initializer() != null && binding.inferredTypeName() == null) {
                    Expr value = expression(binding.initializer(), 0);
                    if (value.kind != Kind.TEXT && value.kind != Kind.INT && value.kind != Kind.BOOL || !value.after.isEmpty())
                        throw unsupported("sealed lifecycle scalar initializer");
                    Local local = bind(binding.name(), value.kind);
                    statement("var " + local.javaName + " = " + value.java + ";");
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.RuntimeCallExpr guard && SealedScalarState.isGuard(guard.operation())) {
                    Expr value = expression(guard, 0);
                    require(value, Kind.VOID);
                    statement(value.java + ";");
                } else if (stmt instanceof Ast.ExprStmt expression && stmt == method.body().getLast()
                        && expression.expression() instanceof Ast.RuntimeCallExpr panic && panic.operation().equals("panic")
                        && panic.arguments().size() == 1 && panic.arguments().getFirst() instanceof Ast.NewExpr error
                        && type(error.type(), "Error") && error.arguments().size() == 1 && preludeError(owner)) {
                    statement("panic(" + scalar(error.arguments().getFirst(), Kind.TEXT, 0) + ");");
                } else if (!(stmt instanceof Ast.ReturnStmt ret && ret.value() == null && stmt == method.body().getLast())) {
                    throw unsupported("unsupported sealed lifecycle statement");
                }
            }
        }
        void addCooperativeMember(Ast.MethodDecl member) {
            if (member.visibility() != Ast.Visibility.PRIVATE || member.isStatic() || member.isAbstract()
                    || member.async() || !member.suspends()
                    || member.critical() || member.structural() || member.explicitReceiverType() != null
                    || !member.genericParameters().isEmpty() || !member.parameters().isEmpty()
                    || !member.annotations().isEmpty() || !member.effects().equals(Ast.EffectSpec.none())
                    || member.name().equals("tear_down") || member.name().equals("init")
                    || member.body().size() != 2 || !(member.body().getFirst() instanceof Ast.ExprStmt stmt)
                    || !cooperate(stmt.expression()) || !(member.body().getLast() instanceof Ast.ReturnStmt ret)
                    || !(ret.value() instanceof Ast.LiteralExpr))
                throw unsupported("only a cooperative scalar member with a literal return is admitted");
            Expr value = expression(ret.value(), 0);
            if (!type(member.returnType(), switch (value.kind) {
                case INT -> "int";
                case TEXT -> "String";
                case BOOL -> "bool";
                default -> throw unsupported("non-scalar cooperative member return");
            }) || cooperativeMembers.putIfAbsent(member.name(), value) != null)
                throw unsupported("ambiguous cooperative member or return type");
        }
        Local local(String name) {
            Local local = locals.get(name);
            if (local == null || moved.contains(name)) throw unsupported("unknown or moved local: " + name);
            return local;
        }
        Local bind(String name, Kind kind) { return bind(name, kind, null); }
        Local bind(String name, Kind kind, StaticNominalAotCompiler.NominalAbi nominal) {
            if (locals.containsKey(name) || name.equals(mail) || name.equals("http") || name.equals("self")
                    || kind == Kind.VOID)
                throw unsupported("unsupported local binding");
            if ((kind == Kind.NOMINAL) != (nominal != null)) throw unsupported("unresolved nominal local");
            Local local = new Local(kind, "v" + nextLocal++, nominal);
            locals.put(name, local);
            if (receiving) {
                fields.append("        private ").append(local.javaType()).append(' ').append(local.javaName).append(";\n");
                if (kind.reference())
                    cleanup.append("                ").append(local.javaName).append(" = null;\n");
            }
            return local;
        }
        void statement(String java) { code.append("                    ").append(java).append('\n'); }
        void after(Expr value) { value.after.forEach(this::statement); }
        void require(Expr value, Kind expected) {
            if (value.kind != expected) throw unsupported("expected " + expected + " value");
        }
        int receive(List<Ast.Stmt> body) {
            if (body.isEmpty()) throw unsupported("empty receive body");
            statement("case 0:");
            if (block(body, null, 0)) throw unsupported("explicit receive return required on every reachable exit");
            return suspensions;
        }

        private Flow snapshot() { return new Flow(new LinkedHashMap<>(locals), new HashSet<>(moved), claimed, ended); }
        private void restore(Flow flow) {
            locals.clear(); locals.putAll(flow.locals);
            moved.clear(); moved.addAll(flow.moved);
            claimed = flow.claimed; ended = flow.ended;
        }
        private void requireSettled(Local local, String name) {
            if (local.kind.future() && !moved.contains(name))
                throw unsupported("live operation Future leaves its lexical receive scope: " + name);
        }
        private void exitScope(Flow entry) {
            for (String name : List.copyOf(locals.keySet())) {
                if (entry.locals.containsKey(name)) continue;
                Local local = locals.remove(name);
                requireSettled(local, name);
                if (local.kind.reference()) statement(local.javaName + " = null;");
                moved.remove(name);
            }
        }
        private void join(Flow entry, List<Flow> paths) {
            restore(entry);
            for (Flow path : paths) {
                if (!path.locals.equals(entry.locals)) throw unsupported("incompatible actor lexical scope join");
                moved.addAll(path.moved);
                claimed |= path.claimed;
                ended |= path.ended;
            }
        }
        private int label() { return ++nextPc; }
        private void go(int label) { statement("pc = " + label + "; continue;"); }
        private void startLabel(int label) { statement("case " + label + ":"); }

        private boolean block(List<Ast.Stmt> body, Loop loop, int depth) {
            if (depth > MAX_STATEMENTS) throw unsupported("receive block nesting budget");
            boolean reachable = true;
            for (Ast.Stmt stmt : body) {
                if (!reachable) break; // checked above, and never run
                if (++emittedStatements > MAX_STATEMENTS * 4) throw unsupported("receive statement budget");
                if (ended && !(stmt instanceof Ast.ReturnStmt)) throw unsupported("work after self.end()");
                if (stmt instanceof Ast.BindingStmt binding) bindStatement(binding);
                else if (stmt instanceof Ast.ExprStmt expr) expressionStatement(expr);
                else if (stmt instanceof Ast.IfStmt conditional) reachable = conditional(conditional, loop, depth + 1);
                else if (stmt instanceof Ast.LoopStmt repeated) reachable = loop(repeated, depth + 1);
                else if (stmt instanceof Ast.ForOfStmt each) forOf(each, depth + 1);
                else if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
                    if (loop == null) throw unsupported("loop control outside loop");
                    exitScope(loop.entry);
                    if (stmt instanceof Ast.BreakStmt) {
                        loop.breaks.add(snapshot());
                        go(loop.exit);
                    } else backedge(loop);
                    reachable = false;
                } else if (stmt instanceof Ast.ReturnStmt returned && returned.value() == null) {
                    locals.forEach((name, local) -> requireSettled(local, name));
                    // Transport owns the outstanding exchange independently of
                    // this source frame. A guest may intentionally omit a response;
                    // the provider's deadline/actor-retirement policy settles it.
                    statement("retireFrame(); return OresScheduler.done(null);");
                    reachable = false;
                } else throw unsupported("unsupported receive statement: " + stmt.getClass().getSimpleName());
            }
            return reachable;
        }

        private void bindStatement(Ast.BindingStmt b) {
            if (b.initializer() == null || b.inferredTypeName() != null)
                throw unsupported("inferred-type binding");
            if (b.initializer() instanceof Ast.TrapExpr trap) { bindTrap(b, trap); return; }
            if (b.initializer() instanceof Ast.AwaitExpr await) {
                Kind result = suspend(await);
                if (result != Kind.TEXT && result != Kind.CHUNK && result != Kind.ORIGIN) throw unsupported("unsupported await binding result");
                if (result == Kind.CHUNK && !type(b.declaredType(), "Array", "int") && b.declaredType() != null)
                    throw unsupported("read_chunk requires Array<int> result");
                Local l = bind(b.name(), result);
                statement(l.javaName + " = (" + result.javaType + ") resume.value();");
            } else if (b.initializer() instanceof Ast.CallExpr call
                    && call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr name && name.name().equals("self")
                    && cooperativeMembers.containsKey(member.member())) {
                if (!call.arguments().isEmpty() || call.typeArgumentsPresent() || call.origin() != Ast.CallOrigin.DIRECT)
                    throw unsupported("invalid cooperative member call");
                statement("LogicalStackQuota.chargeHeapCall();");
                yieldTurn();
                Expr result = cooperativeMembers.get(member.member());
                Local l = bind(b.name(), result.kind);
                statement(l.javaName + " = " + result.java + ";");
            } else {
                Expr value;
                if (type(b.declaredType(), "Option", "int") && b.initializer() instanceof Ast.NameExpr name
                        && name.name().equals("None") && !locals.containsKey("None") && !shadowsBuiltin(owner, "None"))
                    value = expr(Kind.OPTION_INT, "java.util.OptionalLong.empty()");
                else value = expression(b.initializer(), 0);
                if ((value.kind.affine() || value.kind == Kind.NOMINAL) && !(b.initializer() instanceof Ast.CallExpr
                        || b.initializer() instanceof Ast.ListExpr || b.initializer() instanceof Ast.NewExpr))
                    throw unsupported("affine binding requires a fresh operation result");
                if (b.kind() == Ast.BindingKind.LET && value.kind != Kind.TEXT && value.kind != Kind.INT && value.kind != Kind.BOOL)
                    throw unsupported("only a scalar can be rebound");
                Local l = bind(b.name(), value.kind, value.nominal);
                statement(l.javaName + " = " + value.java + ";");
                after(value);
            }
        }
        private void bindTrap(Ast.BindingStmt b, Ast.TrapExpr trap) {
            if (b.kind() == Ast.BindingKind.LET) throw unsupported("a trap! result cannot be rebound");
            boolean outer = trapping;
            trapping = true;
            try {
                if (trap.expression() instanceof Ast.AwaitExpr await) {
                    Local l = bind(b.name(), suspend(await).trapped());
                    statement(l.javaName + " = CompiledResult.resumed(resume);");
                    return;
                }
                Expr value = expression(trap.expression(), 0);
                Local l = bind(b.name(), value.kind.trapped());
                statement("try { " + (value.kind == Kind.VOID ? value.java + "; " + l.javaName + " = CompiledResult.ok(null);"
                        : l.javaName + " = CompiledResult.ok(" + value.java + ");")
                        + " } catch (RuntimeException raised) { " + l.javaName + " = CompiledResult.err(raised); }");
                after(value);
            } finally { trapping = outer; }
        }
        private void assign(Ast.AssignExpr assignment) {
            if (!(assignment.target() instanceof Ast.NameExpr name)) throw unsupported("unsupported assignment target");
            Local target = local(name.name());
            Ast.Expr source = assignment.value();
            if (source instanceof Ast.RuntimeCallExpr transfer && transfer.operation().equals("$binding_transfer")
                    && transfer.arguments().size() == 1) source = transfer.arguments().getFirst();
            if (target.kind != Kind.TEXT && target.kind != Kind.INT && target.kind != Kind.BOOL)
                throw unsupported("only a scalar can be rebound");
            statement(target.javaName + " = " + scalar(source, target.kind, 0) + ";");
        }
        /** Visits an array of this process. Its length bounds the work, so it needs no suspension. */
        private void forOf(Ast.ForOfStmt each, int depth) {
            if (each.asyncIteration()) throw unsupported("asynchronous iteration");
            Expr source = expression(each.iterable(), 0);
            if (!source.after.isEmpty() || !(each.iterable() instanceof Ast.NameExpr))
                throw unsupported("iteration needs a named array");
            Kind element = switch (source.kind) {
                case CHUNK, INTS -> Kind.INT;
                case TEXTS -> Kind.TEXT;
                default -> throw unsupported("iteration over this value");
            };
            Flow entry = snapshot();
            Local index = bind("$index" + nextLocal, Kind.INT);
            Flow inside = snapshot();
            Loop loop = new Loop(inside, label(), label(), new ArrayList<>());
            statement(index.javaName + " = -1L;");
            go(loop.head); startLabel(loop.head);
            statement("if (++" + index.javaName + " >= " + source.java + ".size()) { pc = " + loop.exit + "; continue; }");
            Local item = bind(each.bindingName(), element);
            statement(item.javaName + " = " + (element == Kind.TEXT ? source.java + ".get((int) " + index.javaName + ")"
                    : "CompiledIntArray.at(" + source.java + ", " + index.javaName + ")") + ";");
            if (block(each.body(), loop, depth)) { exitScope(inside); backedge(loop); }
            List<Flow> exits = new ArrayList<>(loop.breaks);
            exits.add(inside);
            join(inside, exits); startLabel(loop.exit);
            exitScope(entry);
        }
        private void expressionStatement(Ast.ExprStmt stmt) {
            if (stmt.expression() instanceof Ast.AwaitExpr await) {
                if (suspend(await) != Kind.VOID) throw unsupported("discarded body result");
            } else if (stmt.expression() instanceof Ast.AssignExpr assignment) assign(assignment);
            else if (cooperate(stmt.expression())) yieldTurn();
            else {
                Expr value = expression(stmt.expression(), 0);
                if (!(value.kind == Kind.INT && stmt.expression() instanceof Ast.CallExpr call
                        && call.callee() instanceof Ast.MemberExpr member && member.member().equals("unwrap")
                        && member.receiver() instanceof Ast.NameExpr name && local(name.name()).kind == Kind.OPTION_INT))
                    require(value, Kind.VOID);
                statement(value.java + ";");
                after(value);
            }
        }

        private boolean conditional(Ast.IfStmt conditional, Loop loop, int depth) {
            if (conditional.branches().isEmpty() || conditional.branches().size() > MAX_STATEMENTS)
                throw unsupported("conditional statement budget");
            Flow entry = snapshot();
            int done = label();
            List<Integer> labels = new ArrayList<>();
            for (Ast.IfBranch branch : conditional.branches()) {
                int arm = label(); labels.add(arm);
                String condition = scalar(branch.condition(), Kind.BOOL, 0);
                statement("if (" + condition + ") { pc = " + arm + "; continue; }");
            }
            if (!snapshot().equals(entry)) throw unsupported("branch condition changes actor ownership");
            int otherwise = conditional.elseBody().isEmpty() ? done : label();
            go(otherwise);
            List<Flow> paths = new ArrayList<>();
            for (int i = 0; i < labels.size(); i++) {
                restore(entry); startLabel(labels.get(i));
                if (block(conditional.branches().get(i).body(), loop, depth)) {
                    exitScope(entry); paths.add(snapshot()); go(done);
                }
            }
            if (otherwise == done) paths.add(entry);
            else {
                restore(entry); startLabel(otherwise);
                if (block(conditional.elseBody(), loop, depth)) {
                    exitScope(entry); paths.add(snapshot()); go(done);
                }
            }
            if (paths.isEmpty()) { restore(entry); return false; }
            join(entry, paths); startLabel(done);
            return true;
        }

        private boolean loop(Ast.LoopStmt repeated, int depth) {
            // Every backedge has already traversed this first suspension site.
            // No unbounded host busy loop or synthesized cooperative yield.
            if (repeated.body().isEmpty() || !startsWithPark(repeated.body().getFirst()))
                throw unsupported("receive loop must start with a checked await or cooperate");
            Flow entry = snapshot();
            Loop loop = new Loop(entry, label(), label(), new ArrayList<>());
            go(loop.head); startLabel(loop.head);
            if (block(repeated.body(), loop, depth)) { exitScope(entry); backedge(loop); }
            if (loop.breaks.isEmpty()) { restore(entry); return false; }
            join(entry, loop.breaks); startLabel(loop.exit);
            return true;
        }
        private boolean startsWithPark(Ast.Stmt stmt) {
            return stmt instanceof Ast.BindingStmt binding && (binding.initializer() instanceof Ast.AwaitExpr
                            || binding.initializer() instanceof Ast.TrapExpr trap && trap.expression() instanceof Ast.AwaitExpr)
                    || stmt instanceof Ast.ExprStmt expr && (expr.expression() instanceof Ast.AwaitExpr || cooperate(expr.expression()));
        }
        private void backedge(Loop loop) {
            if (!snapshot().equals(loop.entry)) throw unsupported("receive loop changes an outer ownership capability");
            go(loop.head);
        }
        void yieldTurn() {
            suspensions++;
            statement("pc = " + label() + "; return OresScheduler.cooperate();");
            startLabel(nextPc);
        }
        void headerBlock(List<Ast.Stmt> body) {
            if (body.size() > MAX_STATEMENTS) throw unsupported("header branch statement budget");
            for (Ast.Stmt stmt : body) {
                if (!(stmt instanceof Ast.ExprStmt expression) || !(expression.expression() instanceof Ast.CallExpr call)
                        || !(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals("set_header")
                        || !(member.receiver() instanceof Ast.NameExpr name) || local(name.name()).kind != Kind.EXCHANGE)
                    throw unsupported("conditional branches may only set headers on the live exchange");
                Expr value = expression(call, 0);
                require(value, Kind.VOID);
                if (!value.after.isEmpty()) throw unsupported("conditional header transfer");
                statement(value.java + ";");
            }
        }

        Kind suspend(Ast.AwaitExpr await) {
            if (await.coreAdapter()) throw unsupported("only direct source await");
            if (receiving && await.expression() instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                    && call.origin() == Ast.CallOrigin.DIRECT && call.callee() instanceof Ast.NameExpr name
                    && name.name().equals("sleep") && !locals.containsKey(name.name()) && !mail.equals(name.name())
                    && !shadowsBuiltin(owner, name.name()) && call.arguments().size() == 1) {
                String millis = scalar(call.arguments().getFirst(), Kind.INT, 0);
                suspensions++;
                if (trapping) statement("trapping = true;");
                statement("pc = " + label() + "; return http.actorSleep(" + millis + ");");
                statement("case " + nextPc + ":");
                return Kind.VOID;
            }
            Expr value = expression(await.expression(), 0);
            if (!value.kind.future()) throw unsupported("unsupported await value");
            statement(trapping ? "{ OresFuture<Object> future; try { future = " + value.java
                    + "; } catch (RuntimeException raised) { future = CompiledResult.refused(raised); } trapping = true;"
                    : "{ var future = " + value.java + ";");
            after(value);
            if (await.expression() instanceof Ast.NameExpr n) {
                moved.add(n.name());
                statement(locals.get(n.name()).javaName + " = null;");
            }
            suspensions++;
            statement("pc = " + label() + "; return OresScheduler.await(future); }");
            startLabel(nextPc);
            return switch (value.kind) {
                case BODY -> Kind.TEXT;
                case CHUNK_READ -> Kind.CHUNK;
                case ORIGIN_READY -> Kind.ORIGIN;
                default -> Kind.VOID;
            };
        }

        Expr expression(Ast.Expr e, int depth) {
            if (depth > MAX_STATEMENTS) throw unsupported("expression nesting budget");
            if (sealedActor != null && e instanceof Ast.RuntimeCallExpr guard && SealedScalarState.isGuard(guard.operation())) {
                var value = HttpScalarGuardAotCompiler.lower(sealedActor, guard, name -> {
                    Local local = locals.get(name);
                    if (local == null || moved.contains(name)) return null;
                    return switch (local.kind) {
                        case TEXT -> new HttpScalarGuardAotCompiler.Scalar("String", local.javaName);
                        case INT -> new HttpScalarGuardAotCompiler.Scalar("int", local.javaName);
                        case BOOL -> new HttpScalarGuardAotCompiler.Scalar("bool", local.javaName);
                        default -> null;
                    };
                });
                Kind kind = switch (value.type()) {
                    case "String" -> Kind.TEXT;
                    case "int" -> Kind.INT;
                    case "bool" -> Kind.BOOL;
                    case "void" -> Kind.VOID;
                    default -> throw unsupported("unverified critical result type");
                };
                return expr(kind, value.java());
            }
            if (e instanceof Ast.CallExpr clock && !clock.typeArgumentsPresent()
                    && clock.origin() == Ast.CallOrigin.DIRECT && clock.arguments().isEmpty()
                    && clock.callee() instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr root
                    && root.name().equals("process") && !locals.containsKey(root.name()) && !mail.equals(root.name())
                    && !shadowsBuiltin(owner, root.name())) {
                if (member.member().equals("monotonic_ns")) return expr(Kind.INT, "System.nanoTime()");
                if (member.member().equals("unix_ms")) return expr(Kind.INT, "System.currentTimeMillis()");
            }
            if (sealedActor != null && e instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                    && call.origin() == Ast.CallOrigin.DIRECT) {
                if (call.callee() instanceof Ast.NameExpr name && name.name().equals("to_string")
                        && !locals.containsKey(name.name()) && !name.name().equals(mail) && !shadowsBuiltin(owner, name.name())
                        && call.arguments().size() == 1) {
                    Expr operand = expression(call.arguments().getFirst(), depth + 1);
                    if ((operand.kind != Kind.INT && operand.kind != Kind.BOOL && operand.kind != Kind.TEXT) || !operand.after.isEmpty())
                        throw unsupported("unsupported scalar conversion");
                    return expr(Kind.TEXT, "String.valueOf(" + operand.java + ")");
                }
                if (!receiving && call.callee() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr receiver && receiver.name().equals("process")
                        && !locals.containsKey(receiver.name()) && !shadowsBuiltin(owner, receiver.name())
                        && member.member().equals("unique_id") && call.arguments().isEmpty())
                    return expr(Kind.TEXT, "java.util.UUID.randomUUID().toString()");
            }
            if (e instanceof Ast.NameExpr n) {
                Local l = local(n.name());
                return new Expr(l.kind, l.javaName, List.of(), l.nominal);
            }
            if (e instanceof Ast.LiteralExpr l) {
                if (l.value() instanceof String s) return expr(Kind.TEXT, quote(s));
                if (l.value() instanceof Long n) return expr(Kind.INT, n + "L");
                if (l.value() instanceof Boolean b) return expr(Kind.BOOL, b.toString());
            }
            if (e instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr n) {
                if (receiving && n.name().equals(mail) && m.member().equals("value"))
                    return expr(Kind.TEXT, "token");
                Local receiver = local(n.name());
                if (receiver.kind == Kind.CHUNK && m.member().equals("size"))
                    return expr(Kind.INT, "(long)" + receiver.javaName + ".size()");
                if (receiver.kind == Kind.EXCHANGE) {
                    var property = HttpExchangeAotProperties.resolve(m.member());
                    if (property != null) {
                        Kind kind = switch (property.scalar()) {
                            case TEXT -> Kind.TEXT;
                            case INT -> Kind.INT;
                            case BOOL -> Kind.BOOL;
                        };
                        return expr(kind, property.read(receiver.javaName));
                    }
                }
            }
            if (e instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr n) {
                Local receiver = local(n.name());
                if (m.member().equals("size") && (receiver.kind == Kind.TEXTS || receiver.kind == Kind.INTS))
                    return expr(Kind.INT, "(long)" + receiver.javaName + ".size()");
                if (receiver.kind == Kind.ORIGIN && m.member().equals("status"))
                    return expr(Kind.INT, "(long)" + receiver.javaName + ".status()");
                if (receiver.kind == Kind.ORIGIN && m.member().equals("header_count"))
                    return expr(Kind.INT, "(long)" + receiver.javaName + ".headerCount()");
            }
            if (e instanceof Ast.UnaryExpr unary && unary.operator().equals("!"))
                return expr(Kind.BOOL, "!(" + scalar(unary.operand(), Kind.BOOL, depth) + ")");
            if (e instanceof Ast.UnaryExpr unary && unary.operator().equals("-"))
                return expr(Kind.INT, "StrictIntegerArithmetic.neg(" + scalar(unary.operand(), Kind.INT, depth) + ")");
            if (e instanceof Ast.ListExpr list) return headers(list.elements(), depth);
            if (e instanceof Ast.NewExpr array && array.arguments().isEmpty() && type(array.type(), "Array", "int"))
                return expr(Kind.INTS, "new CompiledIntArray()");
            if (e instanceof Ast.CallExpr c && !c.typeArgumentsPresent() && c.origin() == Ast.CallOrigin.DIRECT) {
                Expr proxied = proxyCall(c, depth);
                if (proxied != null) return proxied;
            }
            if (e instanceof Ast.BinaryExpr binary) {
                Expr lhs = expression(binary.left(), depth + 1), rhs = expression(binary.right(), depth + 1);
                boolean scalar = lhs.kind == Kind.TEXT || lhs.kind == Kind.INT || lhs.kind == Kind.BOOL;
                if (!scalar || lhs.kind != rhs.kind || !lhs.after.isEmpty() || !rhs.after.isEmpty())
                    throw unsupported("unsupported scalar binary operands");
                String left = lhs.java, right = rhs.java, args = left + ", " + right;
                String operator = binary.valueOperator();
                if (operator.equals("eq") || operator.equals("neq")) {
                    String eq = lhs.kind == Kind.TEXT ? "(" + left + ").equals(" + right + ")"
                            : "(" + left + " == " + right + ")";
                    return expr(Kind.BOOL, operator.equals("eq") ? eq : "!(" + eq + ")");
                }
                if (lhs.kind == Kind.TEXT && operator.equals("+")) return expr(Kind.TEXT, "(" + left + " + " + right + ")");
                if (lhs.kind == Kind.BOOL && Set.of("&&", "||").contains(operator))
                    return expr(Kind.BOOL, "(" + left + " " + operator + " " + right + ")");
                if (lhs.kind != Kind.INT) throw unsupported("unsupported scalar binary operation");
                return switch (operator) {
                    case "+" -> expr(Kind.INT, "Math.addExact(" + args + ")");
                    case "-" -> expr(Kind.INT, "Math.subtractExact(" + args + ")");
                    case "*" -> expr(Kind.INT, "Math.multiplyExact(" + args + ")");
                    case "/" -> throw unsupported("int / int gives a double, which this compiler does not lower");
                    case "%" -> expr(Kind.INT, "StrictIntegerArithmetic.rem(" + args + ")");
                    case "<", "<=", ">", ">=" -> expr(Kind.BOOL, "(" + left + " " + operator + " " + right + ")");
                    default -> throw unsupported("unsupported scalar binary operation");
                };
            }
            if (e instanceof Ast.ConditionalExpr c) {
                Expr condition = expression(c.condition(), depth + 1);
                Expr yes = expression(c.whenTrue(), depth + 1), no = expression(c.whenFalse(), depth + 1);
                require(condition, Kind.BOOL);
                if (yes.kind != no.kind || yes.kind.affine() || yes.kind == Kind.NOMINAL || yes.kind == Kind.VOID
                        || !condition.after.isEmpty() || !yes.after.isEmpty() || !no.after.isEmpty())
                    throw unsupported("unsupported conditional operands");
                return expr(yes.kind, "(" + condition.java + " ? " + yes.java + " : " + no.java + ")");
            }
            if (e instanceof Ast.CallExpr c && !c.typeArgumentsPresent() && c.origin() == Ast.CallOrigin.DIRECT
                    && c.callee() instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr n) {
                List<Ast.Expr> args = c.arguments();
                String receiver = n.name();
                if (receiver.equals("http") && m.member().equals("claim") && receiving && args.size() == 1
                        && !claimed && args.getFirst() instanceof Ast.MemberExpr tokenMember
                        && tokenMember.receiver() instanceof Ast.NameExpr tokenOwner && tokenOwner.name().equals(mail)
                        && tokenMember.member().equals("value")) {
                    claimed = true;
                    return expr(Kind.EXCHANGE, "http.claim(token)");
                }
                if (receiver.equals("self") && m.member().equals("end") && receiving && args.isEmpty()
                        && !ended) {
                    ended = true;
                    return expr(Kind.VOID, "runtime.endCurrentActor()");
                }
                if (locals.containsKey(receiver)) {
                    Local exchange = local(receiver);
                    if (exchange.kind == Kind.NOMINAL) {
                        var accessor = exchange.nominal.accessors().get(m.member());
                        if (accessor == null || !args.isEmpty()) throw unsupported("unsupported compiled nominal member");
                        return expr(scalarKind(accessor.kind()), exchange.javaName + "." + accessor.javaName() + "()");
                    }
                    if (exchange.kind == Kind.OPTION_INT && m.member().equals("unwrap") && args.isEmpty())
                        return expr(Kind.INT, "unwrapInt(" + exchange.javaName + ")");
                    if (exchange.kind != Kind.EXCHANGE) throw unsupported("unsupported method receiver");
                    if (Set.of("header", "query", "param", "cookie").contains(m.member()) && args.size() == 1)
                        return expr(Kind.TEXT, exchange.javaName + "." + m.member() + "(" + scalar(args.getFirst(), Kind.TEXT, depth) + ")");
                    if (m.member().equals("body_text") && args.isEmpty() && receiving)
                        return expr(Kind.BODY, exchange.javaName + ".bodyText()");
                    if (m.member().equals("param_at") && args.size() == 2)
                        return expr(Kind.TEXT, exchange.javaName + ".paramAt(" + scalar(args.get(0), Kind.TEXT, depth)
                                + ", Math.toIntExact(" + scalar(args.get(1), Kind.INT, depth) + "))");
                    if (receiving && m.member().equals("read_chunk") && args.size() == 1)
                        return expr(Kind.CHUNK_READ, exchange.javaName + ".readChunk(Math.toIntExact("
                                + scalar(args.getFirst(), Kind.INT, depth) + "))");
                    if (receiving && m.member().equals("start") && args.size() == 2)
                        return expr(Kind.IO, exchange.javaName + ".start(Math.toIntExact(" + scalar(args.get(0), Kind.INT, depth)
                                + "), " + scalar(args.get(1), Kind.TEXT, depth) + ")");
                    if (receiving && m.member().equals("write") && args.size() == 1)
                        return expr(Kind.IO, exchange.javaName + ".write(" + scalar(args.getFirst(), Kind.TEXT, depth) + ")");
                    if (receiving && m.member().equals("write_bytes") && args.size() == 1)
                        return expr(Kind.IO, exchange.javaName + ".writeBytes(" + scalar(args.getFirst(), Kind.CHUNK, depth) + ")");
                    if (receiving && args.isEmpty() && Set.of("finish", "abort").contains(m.member())) {
                        moved.add(receiver);
                        return new Expr(m.member().equals("finish") ? Kind.RESPONSE : Kind.VOID,
                                exchange.javaName + "." + m.member() + "()", List.of(exchange.javaName + " = null;"));
                    }
                    if (m.member().equals("set_header") && args.size() == 2)
                        return expr(Kind.VOID, exchange.javaName + ".setHeader(" + scalar(args.get(0), Kind.TEXT, depth)
                                + ", " + scalar(args.get(1), Kind.TEXT, depth) + ")");
                    if (m.member().equals("respond") && args.size() == 3) {
                        String arguments = "Math.toIntExact(" + scalar(args.get(0), Kind.INT, depth) + "), "
                                + scalar(args.get(1), Kind.TEXT, depth) + ", " + scalar(args.get(2), Kind.TEXT, depth);
                        return terminal(receiver, Kind.RESPONSE, exchange.javaName + ".respond(" + arguments + ")", List.of());
                    }
                    if (receiving && m.member().equals("respond_bytes") && args.size() == 3) {
                        String arguments = "Math.toIntExact(" + scalar(args.get(0), Kind.INT, depth) + "), "
                                + scalar(args.get(1), Kind.TEXT, depth) + ", " + octets(args.get(2), depth);
                        return terminal(receiver, Kind.RESPONSE, exchange.javaName + ".respondBytes(" + arguments + ")", List.of());
                    }
                    if (receiving && m.member().equals("relay_response") && args.size() == 2) {
                        Taken response = taken(args.get(0), Kind.ORIGIN);
                        return terminal(receiver, Kind.RESPONSE, exchange.javaName + ".relayResponse(" + response.java + ", "
                                + scalar(args.get(1), Kind.INT, depth) + ")", response.after);
                    }
                    if (receiving && m.member().equals("relay") && args.size() == 4) {
                        String status = scalar(args.get(0), Kind.INT, depth), media = scalar(args.get(1), Kind.TEXT, depth);
                        Taken body = taken(args.get(2), Kind.ORIGIN_BODY);
                        return terminal(receiver, Kind.RESPONSE, exchange.javaName + ".relay(Math.toIntExact(" + status + "), "
                                + media + ", " + body.java + ", " + scalar(args.get(3), Kind.INT, depth) + ")", body.after);
                    }
                    if (receiving && m.member().equals("tunnel") && args.size() == 2)
                        return terminal(receiver, Kind.RESPONSE, exchange.javaName + ".tunnel("
                                + scalar(args.get(0), Kind.TEXT, depth) + ", " + scalar(args.get(1), Kind.INT, depth) + ")", List.of());
                    throw unsupported("unsupported HTTP method " + m.member());
                }
                Helper helper = resolve(owner, receiver, m.member(), args.size());
                if (!type(helper.fn.returnType(), "Future", "void")) return pureHelper(helper, args, depth);
                if (args.size() != 3 || !(args.getFirst() instanceof Ast.RuntimeCallExpr move)
                        || !move.operation().equals("take") || move.arguments().size() != 1
                        || !(move.arguments().getFirst() instanceof Ast.NameExpr name))
                    throw unsupported("terminal helper needs explicit exchange transfer");
                Local exchange = local(name.name());
                if (exchange.kind != Kind.EXCHANGE) throw unsupported("terminal helper transfer type");
                moved.add(name.name());
                String status = scalar(args.get(1), Kind.INT, depth);
                Expr body = expression(args.get(2), depth + 1);
                if (!body.after.isEmpty() || body.kind != Kind.TEXT && body.kind != Kind.NOMINAL)
                    throw unsupported("unsupported terminal helper body operand");
                String java = lowerHelper(new Terminal(helper, body.nominal));
                return new Expr(Kind.RESPONSE, (receiving ? "invoke_" : "") + java + "(" + exchange.javaName + ", " + status + ", " + body.java + ")",
                        List.of(exchange.javaName + " = null;"));
            }
            throw unsupported("unsupported receive expression: " + e.getClass().getSimpleName());
        }
        private record Taken(String java, List<String> after) { }

        /** An operation that ends the exchange. Under `trap!` the source may still ask `can_respond`. */
        private Expr terminal(String exchange, Kind kind, String java, List<String> after) {
            List<String> retire = new ArrayList<>(after);
            if (!trapping) {
                moved.add(exchange);
                retire.add(locals.get(exchange).javaName + " = null;");
            }
            return new Expr(kind, java, retire);
        }
        private Taken taken(Ast.Expr argument, Kind expected) {
            if (!(argument instanceof Ast.RuntimeCallExpr move) || !move.operation().equals("take")
                    || move.arguments().size() != 1 || !(move.arguments().getFirst() instanceof Ast.NameExpr name))
                throw unsupported("this argument needs take!");
            Local local = local(name.name());
            if (local.kind != expected) throw unsupported("expected " + expected + " value");
            moved.add(name.name());
            return new Taken(local.javaName, List.of(local.javaName + " = null;"));
        }
        private static Ast.Expr lent(Ast.Expr argument) {
            return argument instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                    && loan.arguments().size() == 1 ? loan.arguments().getFirst() : argument;
        }
        private String octets(Ast.Expr argument, int depth) {
            Expr value = expression(lent(argument), depth + 1);
            if (value.kind != Kind.CHUNK && value.kind != Kind.INTS || !value.after.isEmpty())
                throw unsupported("expected an Array<int>");
            return value.java;
        }
        private Expr headers(List<Ast.Expr> elements, int depth) {
            List<String> pairs = new ArrayList<>();
            for (Ast.Expr element : elements) {
                List<Ast.Expr> pair = element instanceof Ast.TupleExpr tuple ? tuple.elements() : List.of();
                if (pair.size() != 2) throw unsupported("only an array of (String, String) tuples is lowered");
                pairs.add("java.util.List.of(" + scalar(pair.get(0), Kind.TEXT, depth) + ", "
                        + scalar(pair.get(1), Kind.TEXT, depth) + ")");
            }
            return expr(Kind.HEADERS, "java.util.List.<java.util.List<String>>of(" + String.join(", ", pairs) + ")");
        }
        private String headerList(Ast.Expr argument, int depth) {
            Expr value = expression(lent(argument), depth + 1);
            require(value, Kind.HEADERS);
            return value.java;
        }
        /** Origin client, `trap!` result, String and array members. Null when none of them is called. */
        private Expr proxyCall(Ast.CallExpr call, int depth) {
            List<Ast.Expr> args = call.arguments();
            if (call.callee() instanceof Ast.NameExpr fn && !locals.containsKey(fn.name()) && !fn.name().equals(mail)) {
                var functions = owner.module.declarations().stream().filter(d -> d instanceof Ast.FunctionDecl f
                        && f.name().equals(fn.name()) && f.parameters().size() == args.size())
                        .map(d -> (Ast.FunctionDecl) d).toList();
                return functions.size() == 1 ? pureHelper(new Helper(owner, functions.getFirst()), args, depth) : null;
            }
            if (!(call.callee() instanceof Ast.MemberExpr member)) return null;
            String name = member.member();
            if (member.receiver() instanceof Ast.NameExpr root && !locals.containsKey(root.name())) {
                if (root.name().equals(Parser.ORIGIN_CLIENT) && receiving) {
                    if (name.equals("request") && args.size() == 3)
                        return expr(Kind.ORIGIN_READY, "http.origins().request(" + scalar(args.get(0), Kind.TEXT, depth) + ", "
                                + scalar(args.get(1), Kind.TEXT, depth) + ", " + headerList(args.get(2), depth) + ")");
                    if (name.equals("forward") && args.size() == 5) {
                        Expr inbound = expression(lent(args.getFirst()), depth + 1);
                        require(inbound, Kind.EXCHANGE);
                        return expr(Kind.ORIGIN_READY, inbound.java + ".forward(" + scalar(args.get(1), Kind.TEXT, depth) + ", "
                                + scalar(args.get(2), Kind.TEXT, depth) + ", " + headerList(args.get(3), depth) + ", "
                                + scalar(args.get(4), Kind.INT, depth) + ")");
                    }
                    throw unsupported("unsupported origin client operation " + name);
                }
                if (root.name().equals("stdio") && name.equals("log") && args.size() == 1 && receiving
                        && !mail.equals("stdio") && !shadowsBuiltin(owner, "stdio")) {
                    Expr text = expression(args.getFirst(), depth + 1);
                    if (text.kind != Kind.TEXT && text.kind != Kind.INT && text.kind != Kind.BOOL || !text.after.isEmpty())
                        throw unsupported("stdio.log needs a scalar");
                    return expr(Kind.VOID, "CompiledHttpGuest.log(String.valueOf(" + text.java + "))");
                }
                return null;
            }
            // `(take! opened).unwrap()` empties the local. `opened.is_err()` reads it.
            if (member.receiver() instanceof Ast.RuntimeCallExpr move && move.operation().equals("take")
                    && name.equals("unwrap") && args.isEmpty() && move.arguments().getFirst() instanceof Ast.NameExpr result) {
                Local source = local(result.name());
                Taken taken = taken(move, source.kind);
                return new Expr(payload(source), unwrapped(source), taken.after);
            }
            Expr receiver = member.receiver() instanceof Ast.NameExpr || member.receiver() instanceof Ast.LiteralExpr
                    || member.receiver() instanceof Ast.MemberExpr ? expression(member.receiver(), depth + 1) : null;
            if (receiver == null || !receiver.after.isEmpty()) return null;
            String java = receiver.java;
            if (receiver.kind.payload() != null && args.isEmpty()) {
                if (name.equals("is_err")) return expr(Kind.BOOL, java + ".isErr()");
                if (name.equals("is_ok")) return expr(Kind.BOOL, "!" + java + ".isErr()");
                if (name.equals("unwrap") && receiver.kind.payload() == Kind.TEXT || receiver.kind.payload() == Kind.VOID)
                    return expr(receiver.kind.payload(), unwrapped(local(((Ast.NameExpr) member.receiver()).name())));
            }
            if (receiver.kind == Kind.TEXT && args.size() == 1
                    && Set.of("starts_with", "ends_with", "contains_literal").contains(name))
                return expr(Kind.BOOL, "(" + java + ")." + switch (name) {
                    case "starts_with" -> "startsWith";
                    case "ends_with" -> "endsWith";
                    default -> "contains";
                } + "(" + scalar(args.getFirst(), Kind.TEXT, depth) + ")");
            if (name.equals("get") && args.size() == 1) {
                String index = scalar(args.getFirst(), Kind.INT, depth);
                if (receiver.kind == Kind.TEXTS) return expr(Kind.TEXT, java + ".get(Math.toIntExact(" + index + "))");
                if (receiver.kind == Kind.CHUNK || receiver.kind == Kind.INTS)
                    return expr(Kind.INT, "CompiledIntArray.at(" + java + ", " + index + ")");
            }
            if (receiver.kind == Kind.INTS && name.equals("add") && args.size() == 1)
                return expr(Kind.VOID, java + ".append(" + scalar(args.getFirst(), Kind.INT, depth) + ")");
            if (receiver.kind == Kind.ORIGIN) return switch (name) {
                case "header_values" -> expr(Kind.TEXTS, java + ".headerValues(" + scalar(only(args), Kind.TEXT, depth) + ")");
                case "header_name_at" -> expr(Kind.TEXT, java + ".headerNameAt(Math.toIntExact(" + scalar(only(args), Kind.INT, depth) + "))");
                case "header_value_at" -> expr(Kind.TEXT, java + ".headerValueAt(Math.toIntExact(" + scalar(only(args), Kind.INT, depth) + "))");
                case "take_body" -> expr(Kind.ORIGIN_BODY, java + ".takeBody()");
                case "close" -> expr(Kind.IO, java + ".closeAsync()");
                default -> throw unsupported("unsupported origin response member " + name);
            };
            if (receiver.kind == Kind.ORIGIN_BODY) return switch (name) {
                case "read_chunk" -> expr(Kind.CHUNK_READ, java + ".readChunk(Math.toIntExact(" + scalar(only(args), Kind.INT, depth) + "))");
                case "close" -> expr(Kind.IO, java + ".closeAsync()");
                default -> throw unsupported("unsupported origin body member " + name);
            };
            return null;
        }
        private static Ast.Expr only(List<Ast.Expr> args) {
            if (args.size() != 1) throw unsupported("expected one argument");
            return args.getFirst();
        }
        private static Kind payload(Local source) {
            if (source.kind.payload() == null) throw unsupported("unwrap of this value");
            return source.kind.payload();
        }
        private static String unwrapped(Local source) {
            Kind payload = payload(source);
            return payload == Kind.VOID ? source.javaName + ".unwrap()"
                    : source.javaName + ".unwrap(" + payload.javaType.replace("<?>", "") + ".class)";
        }
        Expr pureHelper(Helper helper, List<Ast.Expr> args, int depth) {
            var generated = pureHelpers.get(helper);
            if (generated == null) {
                if (pureHelpers.size() >= MAX_HELPERS) throw unsupported("pure helper graph budget");
                generated = StaticNominalAotCompiler.generateLinked(graph, helper.owner.unit,
                        helper.owner.module.name() + "." + helper.fn.name());
                pureHelpers.put(helper, generated);
                digests.putAll(generated.sourceDigests());
            }
            List<String> arguments = new ArrayList<>();
            if (generated.parameterKinds().size() != args.size()) throw unsupported("pure helper arity");
            for (int i = 0; i < args.size(); i++)
                arguments.add(scalar(args.get(i), scalarKind(generated.parameterKinds().get(i)), depth));
            String code = generated.binaryName() + ".run(" + String.join(", ", arguments) + ")";
            if (generated.nominalAbi() != null)
                return new Expr(Kind.NOMINAL, code, List.of(), generated.nominalAbi());
            return expr(scalarKind(generated.returnKind()), code);
        }
        String scalar(Ast.Expr e, Kind expected, int depth) {
            if (expected == Kind.TEXT && e instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                    && loan.arguments().size() == 1) e = loan.arguments().getFirst();
            Expr value = expression(e, depth + 1);
            require(value, expected);
            if (!value.after.isEmpty()) throw unsupported("effectful scalar operand");
            return value.java;
        }
    }

    private Helper resolve(UnitModule owner, String alias, String name, int arity) {
        var target = StaticJavaAotSupport.importedModule(graph, owner.unit, owner.module, alias);
        if (target == null) throw unsupported("qualified helper target missing");
        UnitModule unit = new UnitModule(target.unit(), target.module());
        var functions = unit.module.declarations().stream()
                .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals(name) && f.parameters().size() == arity
                        && f.visibility() == Ast.Visibility.PUBLIC).map(d -> (Ast.FunctionDecl) d).toList();
        if (functions.size() != 1) throw unsupported("helper overload missing or ambiguous");
        return new Helper(unit, functions.getFirst());
    }

    /** `mut T x` whose body keeps the value, or the older `take! T mut x`. */
    private static boolean ownsWritable(Ast.Param param) {
        return param.receives() != null ? param.receives().writes() : param.consuming() && param.mutable();
    }

    private String lowerHelper(Terminal terminal) {
        Helper helper = terminal.helper;
        if (activeHelpers.contains(terminal)) throw unsupported("recursive terminal helper");
        String prior = helperNames.get(terminal);
        if (prior != null) return prior;
        if (helperNames.size() >= MAX_HELPERS) throw unsupported("terminal helper count budget");
        Ast.FunctionDecl fn = helper.fn;
        if (fn.kind() != Ast.CallableKind.FNC || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                || fn.nonLexical() || fn.trapped() || fn.actorKind() != Ast.ActorKind.NONE
                || !fn.genericParameters().isEmpty() || !fn.annotations().isEmpty()
                || !fn.effects().equals(Ast.EffectSpec.none()) || !type(fn.returnType(), "Future", "void")
                || fn.parameters().size() != 3 || !type(fn.parameters().get(0).type(), "HttpExchange")
                || !ownsWritable(fn.parameters().get(0))
                || fn.parameters().stream().anyMatch(Ast.Param::structural)
                || fn.parameters().subList(1, 3).stream().anyMatch(p -> p.mutable() || p.consuming())
                || !type(fn.parameters().get(1).type(), "int")
                || fn.body().isEmpty() || fn.body().size() > MAX_STATEMENTS
                || !(fn.body().getLast() instanceof Ast.ReturnStmt ret) || ret.value() == null)
            throw unsupported("unsupported terminal helper signature/body");
        boolean nominalBody = terminal.nominal != null;
        if (nominalBody ? !StaticNominalAotCompiler.matchesNominal(graph, helper.owner.unit, helper.owner.module,
                fn.parameters().get(2).type(), terminal.nominal) : !type(fn.parameters().get(2).type(), "String"))
            throw unsupported("terminal helper body type mismatch");
        String javaName = "helper" + helperNames.size();
        helperNames.put(terminal, javaName);
        activeHelpers.add(terminal);
        addDigest(helper.owner.unit);
        Frame frame = new Frame(helper.owner, "", false);
        Local exchange = frame.bind(fn.parameters().get(0).name(), Kind.EXCHANGE);
        Local status = frame.bind(fn.parameters().get(1).name(), Kind.INT);
        Local body = frame.bind(fn.parameters().get(2).name(), nominalBody ? Kind.NOMINAL : Kind.TEXT, terminal.nominal);
        // Terminal helpers may configure headers synchronously before the
        // final transferred response. No hidden suspension or ownership hop.
        frame.headerBlock(fn.body().subList(0, fn.body().size() - 1));
        Expr returned = frame.expression(ret.value(), 0);
        frame.require(returned, Kind.RESPONSE);
        if (!frame.moved.contains(fn.parameters().get(0).name())) throw unsupported("terminal helper failed to transfer exchange");
        helperCode.append("    private static OresFuture<Object> ").append(javaName).append('(')
                .append(exchange.javaType()).append(' ').append(exchange.javaName).append(", long ")
                .append(status.javaName).append(", ").append(body.javaType()).append(' ').append(body.javaName).append(") {\n")
                .append(frame.code).append("        return ").append(returned.java).append(";\n    }\n");
        helperCode.append("    private static OresFuture<Object> invoke_").append(javaName)
                .append("(NativeHttp.Exchange exchange, long status, ").append(body.javaType()).append(" body) {\n")
                .append("        LogicalStackQuota.pushFrame();\n")
                .append("        try { return ").append(javaName).append("(exchange, status, body); }\n")
                .append("        finally { LogicalStackQuota.popFrame(); }\n    }\n");
        activeHelpers.remove(terminal);
        return javaName;
    }

    private static Kind scalarKind(String kind) {
        return switch (kind) {
            case "TEXT" -> Kind.TEXT;
            case "INT" -> Kind.INT;
            case "BOOL" -> Kind.BOOL;
            default -> throw unsupported("unsupported linked scalar type " + kind);
        };
    }

    private static boolean cooperate(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("cooperate")
                && runtime.arguments().isEmpty();
    }

    private static Expr expr(Kind kind, String java) { return new Expr(kind, java, List.of()); }
    private static boolean type(Ast.TypeRef type, String name, String... arguments) {
        if (type == null || !type.name().equals(name) || type.inferArguments() || type.arguments().size() != arguments.length) return false;
        for (int i = 0; i < arguments.length; i++) if (!type(type.arguments().get(i), arguments[i])) return false;
        return true;
    }
    private static IllegalArgumentException unsupported(String why) { return new IllegalArgumentException(PREFIX + why); }

    private static String quote(String value) { return StaticJavaAotSupport.quote(value); }
}
