package dev.oreslang.compiler;

import dev.oreslang.ast.ActorMigration;
import dev.oreslang.ast.Ast;
import dev.oreslang.ast.SealedActorState;
import dev.oreslang.compiler.StaticNominalAotCompiler.Kind;
import dev.oreslang.compiler.StaticNominalAotCompiler.Module;
import dev.oreslang.compiler.StaticNominalAotCompiler.Spawned;
import dev.oreslang.compiler.StaticNominalAotCompiler.Type;
import dev.oreslang.runtime.ActorStartupProfile;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.SealedOwnedState;
import dev.oreslang.runtime.SealedScalarState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oreslang.compiler.StaticJavaAotSupport.quote;
import static dev.oreslang.compiler.StaticNominalAotCompiler.BOOL;
import static dev.oreslang.compiler.StaticNominalAotCompiler.INT;
import static dev.oreslang.compiler.StaticNominalAotCompiler.TEXT;
import static dev.oreslang.compiler.StaticNominalAotCompiler.VOID;

/**
 * Compiles a program that starts ordinary actors. {@code main} becomes one
 * class and each actor another one, so that an actor can also be built alone
 * and replaced in a running program. Nothing of the source is needed at run time.
 *
 * <p>Anything this compiler does not know is refused before it writes a file.
 */
public final class ActorProgramAotCompiler {
    private static final String PACKAGE = "dev.oreslang.generated";
    private static final int MAX_ACTORS = 256;

    /** @param code what {@code atto-deploy} compares two versions of a program by, or null for a single actor */
    public record Generated(String binaryName, Map<String, String> javaSources, List<String> actors, String code) {
        public Generated {
            javaSources = Map.copyOf(javaSources);
            actors = List.copyOf(actors);
        }
    }

    private record Actor(Module module, Ast.ClassDecl source, Spawned spawned) { }
    private record Emitted(String binaryName, String javaSource, String digest, Set<String> starts, Set<Type> sends) { }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final Map<String, Actor> actors = new LinkedHashMap<>();

    private ActorProgramAotCompiler(LinkedProgramRunner.StaticSourceGraph graph) { this.graph = graph; }

    public static Generated compile(Path entry, Map<String, String> environment, Path output) throws IOException {
        Generated generated = generate(entry, environment);
        StaticJavaAotSupport.compile(generated.javaSources(), output);
        return generated;
    }

    private static Generated generate(Path entry, Map<String, String> environment) throws IOException {
        var graph = LinkedProgramRunner.validateCheckedSourceGraph(entry, environment);
        return new ActorProgramAotCompiler(graph).generate(entry.toAbsolutePath().normalize().toString().replace('\\', '/'));
    }

    /**
     * What the code of each actor type is, in lines for {@code atto-deploy changed}, {@code plan} and {@code release}:
     * {@code main DIGEST}, {@code actor A DIGEST}, {@code takes A TYPE}, {@code sends A B TYPE} and {@code starts A B},
     * with tabs. {@code -} is the code outside the actors. A reference names only its messages, so a send counts for
     * each actor that takes them.
     */
    public static String describe(Path entry, Map<String, String> environment) throws IOException {
        return generate(entry, environment).code();
    }

    /**
     * Compiles one actor of a source file, which needs no {@code main}. It can
     * replace the actor of that name in a running program that has the other
     * actors it uses. Null if the actor is not an ordinary one.
     */
    static Generated compileActor(Path entry, String actor, Map<String, String> environment, Path output) throws IOException {
        var graph = LinkedProgramRunner.validateCheckedSourceGraph(entry, environment);
        String unit = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var compiler = new ActorProgramAotCompiler(graph);
        Module owner = null;
        Ast.ClassDecl found = null;
        for (Ast.ModuleDecl module : compiler.entry(unit)) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.ClassDecl c) || !c.name().equals(actor) || c.actorKind() == Ast.ActorKind.NONE) continue;
                if (found != null) throw unsupported("more than one actor " + actor);
                found = c;
                owner = new Module(unit, module);
            }
        }
        if (found == null) throw unsupported("unknown actor " + actor);
        if (found.actorConcurrency().transport() != Ast.ActorTransport.GENERIC || found.actorConcurrency().unaryHttp()
                || claimsRequests(found.methods())) return null;
        compiler.demand(owner, actor);
        Emitted emitted = compiler.emit(compiler.actors.get(actor));
        Map<String, String> sources = Map.of(emitted.binaryName, emitted.javaSource);
        StaticJavaAotSupport.compile(sources, output);
        return new Generated(emitted.binaryName, sources, List.of(actor), null);
    }

    /** Whether {@code http.claim} occurs in it. */
    private static boolean claimsRequests(Object code) {
        if (code instanceof List<?> list) return list.stream().anyMatch(ActorProgramAotCompiler::claimsRequests);
        if (code instanceof Ast.MemberExpr member && member.member().equals("claim")
                && member.receiver() instanceof Ast.NameExpr name && name.name().equals("http")) return true;
        if (code == null || !code.getClass().isRecord() || code.getClass().getEnclosingClass() != Ast.class) return false;
        for (var part : code.getClass().getRecordComponents()) {
            try { if (claimsRequests(part.getAccessor().invoke(code))) return true; }
            catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
        }
        return false;
    }

    private List<Ast.ModuleDecl> entry(String unit) {
        var checked = graph.build().units().get(unit);
        if (checked == null) throw unsupported("missing checked entry unit");
        return checked.program().modules();
    }

    private Generated generate(String unit) {
        Ast.FunctionDecl main = null;
        Ast.ModuleDecl owner = null;
        for (Ast.ModuleDecl module : entry(unit)) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.FunctionDecl f) || !f.name().equals("main")
                        || f.visibility() != Ast.Visibility.PUBLIC) continue;
                if (main != null) throw unsupported("more than one public main");
                main = f;
                owner = module;
            }
        }
        if (main == null || !main.parameters().isEmpty()) throw unsupported("expected one public main without arguments");
        var link = new StaticNominalAotCompiler.ActorLink(graph, new Module(unit, owner), null, this::demand);
        Type result = link.type(main.returnType());
        if (result != VOID && result != INT) throw unsupported("main returns void or int");
        String call = link.call(main);

        Map<String, String> sources = new LinkedHashMap<>();
        List<String> descriptors = new ArrayList<>();
        Map<String, Emitted> all = new LinkedHashMap<>();
        // An actor can start others, which then join the end of this list.
        for (int index = 0; index < actors.size(); index++) {
            Actor actor = List.copyOf(actors.values()).get(index);
            Emitted emitted = emit(actor);
            sources.put(emitted.binaryName, emitted.javaSource);
            all.put(actor.source.name(), emitted);
            descriptors.add("new CompiledActorGuest.ActorDescriptor(" + quote(actor.source.name())
                    + ", ActorRuntime.ActorKind." + actor.source.actorKind().name() + ", "
                    + emitted.binaryName + "::install)");
        }
        String template = """
                package %s;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Objects;
                import dev.oreslang.runtime.*;
                public final class %s {
                    private %s() { }
                    public static void main(String[] args) throws Exception {
                        System.exit(CompiledActorGuest.run(args, actors(), %s::start, %s));
                    }
                    /** The actors that this program can start. */
                    public static List<CompiledActorGuest.ActorDescriptor> actors() {
                        return List.of(%s);
                    }
                    public static CompiledFrame start(CompiledActorGuest host) {
                        return %s;
                    }
                %s}
                """;
        String start = main.suspends() ? call : result == VOID ? "CompiledFrame.of(() -> { " + call + "; return null; })"
                : "CompiledFrame.of(() -> " + call + ")", members = link.members();
        // Without the actors, which an operator can replace while this code stays.
        String outside = NamespaceArtifactIdentity.sourceDigest(template + start + members);
        String name = "ActorProgram_" + NamespaceArtifactIdentity.sourceDigest(template + descriptors + start + members);
        sources.put(PACKAGE + "." + name, template.formatted(PACKAGE, name, name, name, quote(outside),
                String.join(",\n                ", descriptors), start, members));
        StringBuilder code = new StringBuilder("main\t" + outside + "\n");
        all.forEach((actor, emitted) -> code.append("actor\t").append(actor).append('\t').append(emitted.digest).append('\n'));
        all.keySet().forEach(actor -> code.append("takes\t").append(actor).append('\t').append(name(actors.get(actor).spawned.message())).append('\n'));
        messages(code, "-", link.started(), link.sent());
        all.forEach((actor, emitted) -> messages(code, actor, emitted.starts, emitted.sends));
        return new Generated(PACKAGE + "." + name, sources, List.copyOf(actors.keySet()), code.toString());
    }

    private void messages(StringBuilder code, String from, Set<String> starts, Set<Type> sends) {
        Set<String> types = new java.util.TreeSet<>();
        for (Type type : sends) types.add(name(type));
        for (Actor to : actors.values()) {
            String takes = name(to.spawned.message());
            if (types.contains(takes)) code.append("sends\t" + from + "\t" + to.source.name() + "\t" + takes + "\n");
        }
        for (String started : starts) code.append("starts\t" + from + "\t" + started + "\n");
    }

    private Spawned demand(Module caller, String name) {
        Module owner = caller;
        String simple = name;
        boolean external = name.contains(".");
        if (external) {
            int dot = name.lastIndexOf('.');
            var imported = StaticJavaAotSupport.importedModule(graph, caller.unit(), caller.ast(), name.substring(0, dot));
            if (imported == null) throw unsupported("unknown module in " + name);
            owner = new Module(imported.unit(), imported.module());
            simple = name.substring(dot + 1);
        }
        Ast.ClassDecl found = null;
        for (Ast.Decl declaration : owner.ast().declarations()) {
            if (declaration instanceof Ast.ClassDecl c && c.name().equals(simple) && c.actorKind() != Ast.ActorKind.NONE
                    && (!external || c.visibility() == Ast.Visibility.PUBLIC)) {
                if (found != null) throw unsupported("more than one actor " + name);
                found = c;
            }
        }
        if (found == null) throw unsupported("unknown actor " + name);
        Actor known = actors.get(found.name());
        if (known != null) {
            // The name also identifies the actor to an operator who replaces its code.
            if (known.source != found) throw unsupported("two actors with the name " + found.name());
            return known.spawned;
        }
        if (actors.size() == MAX_ACTORS) throw unsupported("more than " + MAX_ACTORS + " actors");
        checkDeclaration(found);
        var types = new StaticNominalAotCompiler.ActorLink(graph, owner, found, this::demand);
        Type mail = types.type(receive(found).parameters().getFirst().type());
        if (mail.kind() != Kind.MAIL) throw unsupported(found.name() + " needs receive(ActorMail<T>)");
        Ast.MethodDecl init = init(found);
        List<Type> arguments = init == null ? List.of()
                : init.parameters().stream().map(p -> types.type(p.type())).toList();
        Actor actor = new Actor(owner, found, new Spawned(found.name(), mail.element(), arguments));
        actors.put(found.name(), actor);
        return actor.spawned;
    }

    private static void checkDeclaration(Ast.ClassDecl actor) {
        String name = actor.name();
        if (actor.actorKind() != Ast.ActorKind.SHARED && actor.actorKind() != Ast.ActorKind.PRIVATE || actor.isAbstract()
                || !actor.parents().isEmpty() || !actor.interfaces().isEmpty() || !actor.genericParameters().isEmpty()
                || !actor.annotations().stream().allMatch(mark -> mark.name().equals(SealedActorState.BLOCK)))
            throw unsupported("unsupported kind of actor " + name);
        if (!actor.fields().isEmpty() && !SealedActorState.holdsBlock(actor))
            throw unsupported("fields of " + name + " outside its state { } block");
        for (Ast.FieldDecl field : actor.fields())
            if (!SealedActorState.isHidden(field.name()))
                throw unsupported("the state { } block of " + name + ", which no handle_state uses");
            else if (!SealedOwnedState.scalar(field.type()))
                throw unsupported("state field " + SealedActorState.sourceName(field.name()) + " of " + name + ", which is not a number, a bool or text");
            else if (field.initializer() == null)
                throw unsupported("state field " + SealedActorState.sourceName(field.name()) + " of " + name + " without a start value");
        if (actor.constructor() != null) throw unsupported("constructor of actor " + name + "; use init");
        for (ActorMigration block : actor.migrations())
            for (ActorMigration.Field field : block.header())
                if (!java.util.Set.of("int", "bool", "String").contains(field.type()))
                    throw unsupported("field " + field.name() + " of type " + field.type() + " in an upgrade block of " + name);
        if (actor.actorMessageContract().declared()) throw unsupported("message contract of " + name);
        var concurrency = actor.actorConcurrency();
        if (concurrency.transport() != Ast.ActorTransport.GENERIC || concurrency.unaryHttp()
                || concurrency.messageConcurrency() != 1 || concurrency.requestConcurrency() != 1)
            throw unsupported("transport or concurrency of " + name);
        if (!actor.sealedStateFields().isEmpty()) SealedScalarState.validateActor(actor);
        for (Ast.MethodDecl method : actor.methods())
            if (method.name().equals("tear_down")) throw unsupported("tear_down of " + name);
            else if (method.name().equals("on_start") && method.suspends()) throw unsupported("on_start of " + name + ", which waits");
        Ast.MethodDecl receive = receive(actor);
        if (receive.parameters().size() != 1 || receive.isStatic()
                || receive.parameters().stream().anyMatch(p -> p.structural() || p.mutable() || p.consuming())
                || !receive.returnType().equals(Ast.TypeRef.simple("void")))
            throw unsupported(name + " needs receive(ActorMail<T>) without a result");
    }

    /**
     * The actor with its state in sealed fields. A block whose guards call functions or have loops
     * became hidden fields when it was parsed; its guards then stand in place in the methods.
     */
    private static Ast.ClassDecl sealed(Ast.ClassDecl actor) {
        if (actor.fields().isEmpty()) return actor;
        List<Ast.ProtectedStateField> state = actor.fields().stream().map(field -> new Ast.ProtectedStateField(
                SealedActorState.sourceName(field.name()), field.type(), field.initializer(), field.bindingKind())).toList();
        return new Ast.ClassDecl(actor.name(), actor.visibility(), actor.isAbstract(), actor.actorKind(), actor.genericParameters(),
                actor.parents(), actor.interfaces(), List.of(), actor.constructor(), actor.methods(), actor.actorConcurrency(),
                state, actor.annotations(), actor.actorMessageContract(), actor.migrations());
    }

    private static Ast.MethodDecl receive(Ast.ClassDecl actor) {
        var found = actor.methods().stream().filter(m -> m.name().equals("receive")).toList();
        if (found.size() != 1) throw unsupported(actor.name() + " needs one receive");
        return found.getFirst();
    }

    private static Ast.MethodDecl init(Ast.ClassDecl actor) { return ActorStartupProfile.init(actor, ignored -> false); }

    private Emitted emit(Actor actor) {
        Ast.ClassDecl source = sealed(actor.source);
        boolean stateful = !source.sealedStateFields().isEmpty(), serial = source.actorConcurrency().serialReceive();
        Map<String, String> uses = new java.util.TreeMap<>();
        var link = new StaticNominalAotCompiler.ActorLink(graph, actor.module, actor.source, (caller, name) -> {
            Spawned used = demand(caller, name);
            uses.put(used.key(), signature(used));
            return used;
        });
        String message = boxed(actor.spawned.message());
        String receive = link.call(receive(source), "mail");
        if (receive(source).suspends()) receive = "host.receive(" + receive + ")";
        Ast.MethodDecl init = init(source);
        List<String> starts = new ArrayList<>();
        for (Type type : actor.spawned.arguments())
            starts.add("(" + boxed(type) + ") arguments.get(" + starts.size() + ")");
        String first = init == null ? "" : link.call(init, starts.toArray(String[]::new)) + ";";
        // The checker refuses an actor with both init and on_start. on_start runs again after a restart, init does not.
        String every = source.methods().stream().filter(m -> m.name().equals("on_start")).findFirst()
                .map(hook -> link.call(hook) + ";").orElse("");
        String build = stateful ? "new State(context.self().id(), %s)" : "new State(context.self().id())";
        String restore = stateful ? build.formatted("UPGRADE.restart(type, image, committed, context)") : build;
        String create = stateful ? build.formatted(HttpReceiveAotCompiler.allocation(source, serial)) : build;
        String template = """
                package %s;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Objects;
                import dev.oreslang.runtime.*;
                public final class %s implements CompiledActorCode {
                    private final SharedCodeImageStore.CodeImage image;
                    private final CompiledActorGuest host;
                    private %s(SharedCodeImageStore.CodeImage image, CompiledActorGuest host) {
                        this.image = Objects.requireNonNull(image);
                        this.host = Objects.requireNonNull(host);
                    }
                    public static CompiledActorCode install(SharedCodeImageStore store, CompiledActorGuest host) {
                        return new %s(store.publishCompiled(%s.class.getName(), "%s"), host);
                    }
                    @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                    @Override public String arguments() { return %s; }
                    @Override public String signature() { return %s; }
                    @Override public java.util.Map<String, String> uses() { return java.util.Map.ofEntries(%s); }
                    private record State(ActorRuntime.ActorId ownerActorId%s) implements ActorRuntime.ActorOwnedGuestState {
                        @Override public boolean serialReceive() { return %s; }
                        @Override public boolean reentrantSourceReceive() { return %s; }
                        @Override public boolean trackSteps() { %sreturn true; }%s
                    }
                    private void requireSelf(String type, ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || context.kind() != ActorRuntime.ActorKind.%s
                                || context.codeImage().orElse(null) != image)
                            throw new SecurityException("compiled actor identity mismatch");
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                            ActorRuntime.ActorContext<Object> context) {
                        return initializeActorWithArgs(type, context, List.of());
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState initializeActorWithArgs(String type,
                            ActorRuntime.ActorContext<Object> context, List<Object> arguments) {
                        requireSelf(type, context);
                        if (arguments.size() != %d) throw new SecurityException("wrong number of start values");
                        State state = %s;
                        try {
                            %s
                            return state;
                        } catch (RuntimeException | Error failure) { state.releaseState(); throw failure; }
                    }
                    @Override public Object committedState(String type, ActorRuntime.ActorOwnedGuestState raw) {
                        return %s;
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState restartActor(String type, Object committed,
                            ActorRuntime.ActorContext<Object> context) {
                        requireSelf(type, context);
                        State state = %s;
                        try {
                            %s
                            return state;
                        } catch (RuntimeException | Error failure) { state.releaseState(); throw failure; }
                    }
                    @Override public void reportFailure(String type, Throwable failure, boolean restarts) {
                        host.reportFailure(type, failure, restarts);
                    }
                    @Override public boolean acceptsMessage(String type, Object message) { return message instanceof %s; }
                    @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState raw,
                            ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || !(raw instanceof State state) || !state.ownerActorId().equals(context.self().id())
                                || !mail.recipient().equals(context.self().id()) || !(mail.value() instanceof %s))
                            throw new SecurityException("compiled actor receive mismatch");
                        %s;
                    }
                %s%s}
                """;
        List<String> computed = new ArrayList<>();
        for (ActorMigration block : source.migrations()) {
            // The hidden function of an assignment takes all fields that the block reads from.
            var from = block.reverse() ? ActorMigration.fields(source.fields(), source.sealedStateFields()) : block.header();
            String[] values = from.stream().map(field -> "(" + switch (field.type()) {
                case "int" -> "Long";
                case "bool" -> "Boolean";
                default -> "String";
            } + ") from.get(" + quote(field.name()) + ")").toArray(String[]::new);
            for (String field : block.computed()) {
                Ast.MethodDecl function = source.methods().stream().filter(m -> m.name().equals(block.function(field))).findFirst().orElseThrow();
                computed.add("case " + quote(block.index() + " " + field) + " -> " + link.call(function, values) + ";");
            }
        }
        String members = link.members(), typeName = quote(source.name());
        String hooks = HttpReceiveAotCompiler.upgradeHooks(source, name(actor.spawned.message()), "void", computed);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < actor.spawned.arguments().size(); i++) {
            Type type = actor.spawned.arguments().get(i);
            names.add(init.parameters().get(i).name() + ":" + (type == INT || type == TEXT ? name(type) : "other"));
        }
        List<String> entries = new ArrayList<>();
        uses.forEach((used, signature) -> entries.add("java.util.Map.entry(" + quote(used) + ", " + quote(signature) + ")"));
        List<Object> parts = new ArrayList<>(List.of(quote(names.isEmpty() ? "none" : String.join(",", names)), quote(signature(actor.spawned)),
                String.join(", ", entries), stateful ? ", CompiledScalarState state" : "", serial, !serial,
                stateful ? "state.trackSteps(); " : "", stateful ? """

                        @Override public CompiledScalarState compiledScalarState() { return state; }
                        @Override public void releaseState() { state.close(); }
                        @Override public void commitStep() { state.commitStep(); }
                        @Override public void rollbackStep() { state.rollbackStep(); }""".indent(0).stripTrailing() : "",
                typeName, source.actorKind().name(), actor.spawned.arguments().size(), create,
                first + every, stateful ? "UPGRADE.committed(((State) raw).state())" : "java.util.Map.of()", restore, every,
                message, typeName, message, receive, members));
        // Built from the generated code alone, so an actor that did not change keeps its identity when its program does.
        String digest = NamespaceArtifactIdentity.sourceDigest(template + parts + hooks);
        String name = "Actor_" + digest;
        parts.addAll(0, List.of(PACKAGE, name, name, name, name, digest));
        parts.add(hooks.replace(HttpReceiveAotCompiler.CODE_PLACEHOLDER, digest));
        return new Emitted(PACKAGE + "." + name, template.formatted(parts.toArray()), digest, link.started(), link.sent());
    }

    private static String name(Type type) {
        return type.kind() == Kind.ACTOR ? "ActorRef<" + name(type.element()) + ">" : type == TEXT ? "String" : type == INT ? "int" : "bool";
    }

    /** {@code (String, int) int}: its start values and then its messages. */
    private static String signature(Spawned actor) {
        return "(" + String.join(", ", actor.arguments().stream().map(ActorProgramAotCompiler::name).toList()) + ") " + name(actor.message());
    }

    private static String boxed(Type type) {
        if (type == INT) return "Long";
        if (type == BOOL) return "Boolean";
        if (type == TEXT) return "String";
        if (type.kind() == Kind.ACTOR) return "ActorRuntime.ActorRef<Object>";
        throw unsupported("start value of an unsupported type");
    }

    private static IllegalArgumentException unsupported(String reason) {
        return new IllegalArgumentException("ATTO_ACTOR_AOT: " + reason);
    }
}
