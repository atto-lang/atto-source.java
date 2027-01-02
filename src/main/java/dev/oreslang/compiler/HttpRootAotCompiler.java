package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.compiler.StaticNominalAotCompiler.Kind;
import dev.oreslang.compiler.StaticNominalAotCompiler.Type;
import dev.oreslang.compiler.StaticNominalAotCompiler.ValueMode;
import static dev.oreslang.compiler.StaticNominalAotCompiler.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline lowering of a checked, bounded HTTP source root to a resumable
 * scheduler task. The generated root decides when to accept, dispatch,
 * respond, print, stop and return. It does not evaluate source at runtime.
 */
public final class HttpRootAotCompiler {
    private static final String PACKAGE = "dev.oreslang.generated";
    private static final int MAX_LABELS = 512;
    private static final int MAX_LOCALS = 256;
    private static final int MAX_DEPTH = 64;

    public record Generated(String binaryName, Map<String, String> javaSources,
                            Map<String, String> sourceDigests, int labels, int actorTypes) {
        public Generated {
            javaSources = Map.copyOf(javaSources);
            sourceDigests = Map.copyOf(sourceDigests);
        }
    }

    public static Generated compile(Path entry, Map<String, String> environment, Path output) throws IOException {
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        String unit = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        Generated generated = new HttpRootAotCompiler(graph, unit).generate();
        StaticJavaAotSupport.compile(generated.javaSources(), output);
        return generated;
    }

    private record Value(Type type, String code, ValueMode mode) { }
    private record Local(String name, Type type, boolean rebind, boolean writable) {
        String read() { return type.reference() ? name + ".get()" : name; }
        String assign(String expression) {
            return name + " = " + (type.reference() ? "new Slot<>(" + expression + ")" : expression) + ";";
        }
    }
    private record Loop(int head, int leave) { }
    private record Actor(String sourceName, String typeName, Ast.ActorKind kind,
                         HttpReceiveAotCompiler.Generated generated) { }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final String unit;
    private final Map<String, Actor> actors = new LinkedHashMap<>();
    private final Map<Integer, String> labels = new LinkedHashMap<>();
    private final List<Local> fields = new ArrayList<>();
    private StaticNominalAotCompiler.RootLink link;
    private int nextLabel;
    private boolean dispatcher;

    private HttpRootAotCompiler(LinkedProgramRunner.StaticSourceGraph graph, String unit) {
        this.graph = graph; this.unit = unit;
    }

    private Generated generate() {
        var checked = graph.build().units().get(unit);
        if (checked == null) throw unsupported("missing checked root unit");
        rejectBuiltinShadowing(checked.program());
        List<Ast.FunctionDecl> roots = checked.program().modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof Ast.FunctionDecl fn
                        && fn.name().equals("main") && fn.visibility() == Ast.Visibility.PUBLIC)
                .map(declaration -> (Ast.FunctionDecl)declaration).toList();
        if (roots.size() != 1) throw unsupported("expected one public main");
        Ast.FunctionDecl main = roots.getFirst();
        Ast.ModuleDecl owner = checked.program().modules().stream()
                .filter(module -> module.declarations().stream().anyMatch(declaration -> declaration == main))
                .findFirst().orElseThrow();
        link = new StaticNominalAotCompiler.RootLink(graph,
                new StaticNominalAotCompiler.Module(unit, owner), main, this::demandActor);
        if (main.kind() != Ast.CallableKind.FNC || !main.suspends() || main.async() || main.generator()
                || main.structural() || main.nonLexical() || main.trapped()
                || main.actorKind() != Ast.ActorKind.NONE || main.namedLifetimes() != null
                || !main.parameters().isEmpty() || !main.genericParameters().isEmpty()
                || !main.annotations().isEmpty() || !main.effects().isEmpty())
            throw unsupported("expected an ordinary checked susp fnc main without arguments");
        Type result = link.type(main.returnType());
        if (result != VOID && result != INT) throw unsupported("main returns void or int");

        int missingReturn = label("throw new IllegalStateException(\"compiled root fell through\");");
        int entry = block(main.body(), 0, new LinkedHashMap<>(), missingReturn, null, result, 0);
        String rootTask = task("Root", entry, "", "");
        String nominalMembers = link.members();
        List<String> descriptors = new ArrayList<>();
        Map<String, String> sources = new LinkedHashMap<>();
        for (Actor actor : actors.values()) {
            var generated = actor.generated;
            descriptors.add("new CompiledHttpGuest.ActorDescriptor(" + quote(actor.sourceName) + ", "
                    + quote(actor.typeName) + ", ActorRuntime.ActorKind." + actor.kind.name()
                    + ", " + generated.binaryName() + "::install)");
            generated.linkedJavaSources().forEach((name, content) -> addSource(sources, name, content));
            addSource(sources, generated.binaryName(), generated.javaSource());
        }
        String template = """
                package %s;
                import java.util.List;
                import java.util.ArrayList;
                import java.util.Objects;
                import dev.oreslang.runtime.*;
                public final class %s {
                    private %s() { }
                    public static void main(String[] args) throws Exception {
                        System.exit(CompiledHttpGuest.run(args, List.of(%s), Root::new));
                    }
                %s%s}
                """;
        Map<String, String> digests = new LinkedHashMap<>();
        graph.build().units().forEach((id, compiled) -> digests.put(id, compiled.sourceDigest()));
        String digest = NamespaceArtifactIdentity.sourceDigest(template + new java.util.TreeMap<>(digests)
                + rootTask + descriptors + nominalMembers);
        String name = "HttpRoot_" + digest;
        String binaryName = PACKAGE + "." + name;
        addSource(sources, binaryName, template.formatted(PACKAGE, name, name,
                String.join(", ", descriptors), nominalMembers, rootTask));
        return new Generated(binaryName, sources, digests, labels.size(), actors.size());
    }

    /** A dispatch method uses the same suspension and cleanup lowering as main.
     * Each lane receives its own exchange owner and a read loan of the snapshot. */
    static String dispatchTask(LinkedProgramRunner.StaticSourceGraph graph, String unit, RootLink link,
                               String name, Type receiver, Ast.MethodDecl method) {
        var task = new HttpRootAotCompiler(graph, unit);
        task.link = link;
        task.dispatcher = true;
        Local self = new Local("receiver", receiver, false, false);
        Local exchange = new Local("request", EXCHANGE, false, true);
        task.fields.add(self);
        task.fields.add(exchange);
        var scope = Map.of("self", self, method.parameters().getFirst().name(), exchange);
        int finished = task.label("retireLocals(); pc = -1; return OresScheduler.done(null);");
        int entry = task.block(method.body(), 0, scope, finished, null, VOID, 0);
        return task.task(name, entry, ", " + link.javaType(receiver) + " self, NativeHttp.Exchange exchange",
                " receiver = Slot.lent(self); request = new Slot<>(exchange);");
    }

    private String task(String name, int entry, String parameters, String initialize) {
        StringBuilder declarations = new StringBuilder(), cleanup = new StringBuilder();
        for (Local local : fields) {
            declarations.append("        private ").append(local.type.reference()
                            ? "Slot<" + link.javaType(local.type) + ">" : link.javaType(local.type))
                    .append(' ').append(local.name).append(";\n");
            if (local.type.reference() || local.type == TEXT)
                cleanup.append("            ").append(local.name).append(" = null;\n");
        }
        StringBuilder cases = new StringBuilder();
        new java.util.TreeMap<>(labels).forEach((id, code) ->
                cases.append("                case ").append(id).append(" -> {\n                    ")
                        .append(code).append("\n                }\n"));
        String result = dispatcher ? "Object" : "Integer";
        return """
                    private static final class %s implements OresScheduler.CleanupAwareTask<%s> {
                        private final CompiledHttpGuest host;
                        private int pc = %d;
                        private boolean started, waiting;
                        %s(CompiledHttpGuest host%s) { this.host = host;%s }
                %s        private void retireLocals() {
                %s        }
                        @Override public OresScheduler.Step<%s> resume(OresScheduler.Resume resume) throws Exception {
                            if (OresScheduler.cancellationCleanupTurn()) {
                                retireLocals(); pc = -1; return OresScheduler.done(%s);
                            }
                            if (!started) {
                                if (!resume.initial()) throw new IllegalStateException("non-initial compiled root resume");
                                started = true;
                            } else {
                                if (!waiting || resume.initial()) throw new IllegalStateException("stale compiled root resume");
                                waiting = false;
                                if (resume.failure() != null) {
                                    Throwable cause = OresFuture.unwrap(resume.failure());
                                    if (cause instanceof Exception checked) throw checked;
                                    if (cause instanceof Error error) throw error;
                                    throw new IllegalStateException("compiled root await failed", cause);
                                }
                            }
                            while (true) {
                                switch (pc) {
                %s                    default -> throw new IllegalStateException("compiled root already retired");
                                }
                            }
                        }
                    }
                """.formatted(name, result, entry, name, parameters, initialize, declarations, cleanup,
                        result, dispatcher ? "null" : "0", cases);
    }

    private static void rejectBuiltinShadowing(Ast.Program program) {
        java.util.Set<String> names = java.util.Set.of("http", "stdio");
        boolean imports = program.imports().stream().anyMatch(imported -> imported.wildcard()
                || imported.names().stream().anyMatch(name -> names.contains(ImportRules.localName(imported, name)))
                || imported.namespace() != null && names.contains(imported.namespace()));
        boolean declarations = program.modules().stream().anyMatch(module -> names.contains(module.name())
                || module.declarations().stream().anyMatch(declaration ->
                        declaration instanceof Ast.FunctionDecl fn && names.contains(fn.name())
                        || declaration instanceof Ast.ClassDecl c && names.contains(c.name())
                        || declaration instanceof Ast.FieldDecl field && names.contains(field.name())));
        if (imports || declarations || program.namespace() != null && names.contains(program.namespace()))
            throw unsupported("ambiguous compiled root builtin binding");
    }

    private int allocate() {
        if (nextLabel == MAX_LABELS) throw unsupported("root label budget exceeded");
        return nextLabel++;
    }
    private int label(String code) { int id = allocate(); labels.put(id, code); return id; }
    private static String jump(int id) { return "pc = " + id + "; continue;"; }

    private int block(List<Ast.Stmt> body, int offset, Map<String, Local> scope, int after,
                      Loop loop, Type result, int depth) {
        if (depth > MAX_DEPTH || body.size() > MAX_LOCALS)
            throw unsupported("root block nesting or statement budget exceeded");
        if (offset == body.size()) return after;
        Ast.Stmt stmt = body.get(offset);
        int id = allocate();
        if (stmt instanceof Ast.BindingStmt binding) {
            if (binding.initializer() == null || binding.inferredTypeName() != null || scope.containsKey(binding.name()))
                throw unsupported("unsupported root binding " + binding.name());
            Ast.Expr init = binding.initializer();
            boolean awaits = init instanceof Ast.AwaitExpr;
            if (init instanceof Ast.AwaitExpr awaited && awaited.coreAdapter())
                throw unsupported("unsupported core await adapter");
            Type declared = binding.declaredType() == null ? null : link.type(binding.declaredType());
            Value initializer = awaits ? awaitValue(((Ast.AwaitExpr)init).expression(), scope)
                    : expression(init, scope, 0, declared);
            Type type = awaits ? awaitedType(initializer) : initializer.type;
            if (!awaits && type.reference() && initializer.mode != ValueMode.OWNER)
                throw unsupported("root affine binding requires an actual owner transfer");
            if (type == VOID || declared != null && !declared.equals(type))
                throw unsupported("root binding type mismatch " + binding.name());
            if (fields.size() == MAX_LOCALS) throw unsupported("root local budget exceeded");
            Local local = new Local("v" + fields.size(), type, binding.kind() == Ast.BindingKind.LET,
                    binding.mutableReferent() || binding.kind() == Ast.BindingKind.VAL);
            fields.add(local);
            Map<String, Local> nextScope = new LinkedHashMap<>(scope);
            nextScope.put(binding.name(), local);
            int next = block(body, offset + 1, nextScope, after, loop, result, depth);
            if (awaits) {
                int resumed = label(local.assign(resumedValue(type)) + " " + jump(next));
                labels.put(id, park(resumed, initializer.code));
            } else labels.put(id, local.assign(initializer.code) + " " + jump(next));
            return id;
        }
        if (stmt instanceof Ast.ReturnStmt ret) {
            Value value = ret.value() == null ? new Value(VOID, "", ValueMode.COPY) : expression(ret.value(), scope, 0, result);
            require(result, value.type);
            String exit = result == VOID ? "0" : "Math.toIntExact(" + value.code + ")";
            labels.put(id, dispatcher ? "retireLocals(); pc = -1; return OresScheduler.done(null);"
                    : "int exit = " + exit + "; retireLocals(); pc = -1; return OresScheduler.done(exit);");
            return id;
        }
        if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
            if (loop == null) throw unsupported("root control exit outside loop");
            labels.put(id, jump(stmt instanceof Ast.BreakStmt ? loop.leave : loop.head));
            return id;
        }
        if (stmt instanceof Ast.IfStmt conditional) {
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            StringBuilder select = new StringBuilder();
            for (Ast.IfBranch branch : conditional.branches()) {
                Value test = expression(branch.condition(), scope, 0); require(BOOL, test.type);
                int branchHead = block(branch.body(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
                select.append("if (").append(test.code).append(") { ").append(jump(branchHead)).append(" } ");
            }
            int otherwise = block(conditional.elseBody(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
            labels.put(id, select + jump(otherwise));
            return id;
        }
        if (stmt instanceof Ast.LoopStmt repeated) {
            if (repeated.body().isEmpty() || !parksAtHead(repeated.body().getFirst()))
                throw unsupported("root loop must begin with an explicit await or cooperate");
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            int leave = allocate();
            int fieldStart = fields.size();
            int bodyHead = block(repeated.body(), 0, new LinkedHashMap<>(scope), id,
                    new Loop(id, leave), result, depth + 1);
            StringBuilder clear = new StringBuilder();
            for (Local local : fields.subList(fieldStart, fields.size())) {
                if (local.type.reference() || local.type == TEXT) clear.append(local.name).append(" = null; ");
            }
            labels.put(id, clear + jump(bodyHead));
            labels.put(leave, clear + jump(next));
            return id;
        }
        if (stmt instanceof Ast.BlockStmt nested && !nested.localStreamTerminal()) {
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            int head = block(nested.body(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
            labels.put(id, jump(head)); return id;
        }
        if (!(stmt instanceof Ast.ExprStmt statement))
            throw unsupported("unsupported root statement " + stmt.getClass().getSimpleName());
        Ast.Expr expr = statement.expression();
        int next = block(body, offset + 1, scope, after, loop, result, depth);
        if (isCooperate(expr)) {
            labels.put(id, "pc = " + next + "; waiting = true; return OresScheduler.cooperate();");
        } else if (expr instanceof Ast.AwaitExpr await && !await.coreAdapter()) {
            Value wait = awaitValue(await.expression(), scope);
            require(VOID, awaitedType(wait));
            labels.put(id, park(next, wait.code));
        } else if (expr instanceof Ast.AssignExpr assignment && assignment.target() instanceof Ast.NameExpr name) {
            Local local = local(scope, name.name());
            if (!local.rebind || local.type.reference()) throw unsupported("unsupported root rebinding");
            Ast.Expr value = assignment.value();
            if (value instanceof Ast.RuntimeCallExpr transfer && transfer.operation().equals("$binding_transfer")
                    && transfer.arguments().size() == 1) value = transfer.arguments().getFirst();
            Value replacement = expression(value, scope, 0, local.type); require(local.type, replacement.type);
            labels.put(id, local.assign(replacement.code) + " " + jump(next));
        } else {
            Value value = expression(expr, scope, 0);
            if (isPrint(expr)) {
                require(VOID, awaitedType(value));
                labels.put(id, park(next, value.code));
            } else {
                if (value.type == VOID) labels.put(id, value.code + "; " + jump(next));
                else if (!value.type.reference()) labels.put(id, "var discarded = " + value.code + "; " + jump(next));
                else throw unsupported("discarded root owner requires explicit retirement");
            }
        }
        return id;
    }

    private static boolean parksAtHead(Ast.Stmt statement) {
        return statement instanceof Ast.BindingStmt binding && binding.initializer() instanceof Ast.AwaitExpr
                || statement instanceof Ast.ExprStmt e && (e.expression() instanceof Ast.AwaitExpr || isCooperate(e.expression()));
    }
    private static boolean isCooperate(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr op && op.operation().equals("cooperate") && op.arguments().isEmpty();
    }
    private static boolean isPrint(Ast.Expr expr) {
        return expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr method
                && method.receiver() instanceof Ast.NameExpr owner && owner.name().equals("stdio")
                && (method.member().equals("println") || method.member().equals("log"));
    }
    private static String park(int next, String expression) {
        return "pc = " + next + "; waiting = true; return OresScheduler.await(" + expression + ");";
    }
    private Value awaitValue(Ast.Expr expr, Map<String, Local> scope) {
        if (expr instanceof Ast.NameExpr name) {
            Local local = local(scope, name.name());
            if (local.type.kind() != Kind.FUTURE) throw unsupported("await requires a typed root future");
            return new Value(local.type, local.name + ".take()", ValueMode.OWNER);
        }
        return expression(expr, scope, 0);
    }

    private static Type awaitedType(Value value) {
        if (value.type.kind() != Kind.FUTURE) throw unsupported("await requires a typed root future");
        Type result = value.type.element();
        if (result != EXCHANGE && result != VOID) throw unsupported("unsupported root await payload");
        return result;
    }
    private static String resumedValue(Type type) {
        if (type != EXCHANGE) throw unsupported("unsupported resumed binding");
        return "(NativeHttp.Exchange) Objects.requireNonNull(resume.value())";
    }
    private static Local local(Map<String, Local> scope, String name) {
        Local local = scope.get(name);
        if (local == null) throw unsupported("unresolved root local " + name);
        return local;
    }

    private Value expression(Ast.Expr expr, Map<String, Local> scope, int depth) {
        return expression(expr, scope, depth, null);
    }

    private Value expression(Ast.Expr expr, Map<String, Local> scope, int depth, Type expected) {
        Map<String, StaticNominalAotCompiler.Local> linked = new LinkedHashMap<>();
        scope.forEach((name, local) -> linked.put(name, new StaticNominalAotCompiler.Local(
                local.type, local.name, local.type.reference(), local.writable, local.rebind)));
        StaticNominalAotCompiler.Value value = link.expression(expr, linked, expected);
        return new Value(value.type(), value.code(), value.mode());
    }

    private String demandActor(StaticNominalAotCompiler.Module caller, String name) {
        StaticNominalAotCompiler.Module owner = caller;
        String simple = name;
        boolean external = false;
        if (name.contains(".")) {
            int dot = name.indexOf('.');
            String prefix = name.substring(0, dot);
            simple = name.substring(dot + 1);
            if (!prefix.equals(caller.ast().name())) {
                var imported = StaticJavaAotSupport.importedModule(graph, caller.unit(), caller.ast(), prefix);
                if (imported == null) throw unsupported("unavailable source actor module " + prefix);
                owner = new StaticNominalAotCompiler.Module(imported.unit(), imported.module());
                external = true;
            }
        }
        final String actorName = simple;
        final boolean importedActor = external;
        List<Ast.ClassDecl> candidates = owner.ast().declarations().stream()
                .filter(declaration -> declaration instanceof Ast.ClassDecl c && c.name().equals(actorName)
                        && c.actorKind() != Ast.ActorKind.NONE
                        && (!importedActor || c.visibility() == Ast.Visibility.PUBLIC))
                .map(declaration -> (Ast.ClassDecl)declaration).toList();
        if (candidates.size() != 1) throw unsupported("unknown or ambiguous source actor " + name);
        Ast.ClassDecl actor = candidates.getFirst();
        String key = NamespaceArtifactIdentity.sourceDigest(owner.unit() + "|" + owner.ast().name() + "|" + actor.name());
        if (!actors.containsKey(key)) {
            var generated = HttpReceiveAotCompiler.generateLinked(graph, owner.unit(), actor.name());
            actors.put(key, new Actor(key, actor.name(), actor.actorKind(), generated));
        }
        return key;
    }

    private static String quote(String text) { return StaticJavaAotSupport.quote(text); }
    private static void require(Type expected, Type actual) {
        if (!expected.equals(actual)) throw unsupported("expected " + expected + ", got " + actual);
    }
    private static void addSource(Map<String, String> sources, String name, String content) {
        String previous = sources.putIfAbsent(name, content);
        if (previous != null && !previous.equals(content)) throw unsupported("conflicting generated class identity");
    }
    private static IllegalArgumentException unsupported(String reason) {
        return new IllegalArgumentException("ATTO_HTTP_ROOT_AOT: " + reason);
    }
}
