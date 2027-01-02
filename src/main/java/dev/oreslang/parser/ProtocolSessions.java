package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.ExtensionMethods;

import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Actors that implement a {@code define protocol} (atto-spec actor-protocol-typestate-v1, "Unary protocols that run").
 *
 * <p>A client holds a handle that knows its state. Here every handle is followed through its function by name, with the
 * exact set of open ones at each place: ways that meet must agree, and no way out may leave one open. Any use that this
 * class does not know is refused. After that proof the states are not needed any more: a handle becomes the
 * {@code ActorRef} of its actor, and a step becomes a call of a generated function that gives only the answer.</p>
 *
 * <p>An actor with a protocol and the functions that take or give its handles stay in their file.</p>
 */
final class ProtocolSessions {
    private static final String HANDLE = "ProtocolHandle";

    /** The type {@code ProtocolHandle<Actor, Protocol, State>}. */
    private record State(String actor, ActorProtocolTypestateV1.Protocol protocol, String name) {
        boolean terminal() { return protocol.terminalStates().contains(name); }
        @Override public String toString() { return HANDLE + "<" + actor + ", " + protocol.name() + ", " + name + ">"; }
    }

    private enum Kind {
        NONE, HANDLE,
        /** A {@code Result} or {@code Option} that may hold a handle. */
        WRAPPED,
        /** A call of a suspending function that takes or gives a handle, until it is awaited. */
        CALL,
        /** {@code handle.call(message)}, until it is awaited. */
        STEP,
        /** The {@code Result} of a step. */
        ANSWERED,
        /** The answer and the next handle. */
        PAIR
    }

    /**
     * What an expression gives.
     * @param state the handle, or the next one of a step
     * @param ref the local that holds the actor of a step
     * @param message the message type of a step
     * @param awaited what a {@link Kind#CALL} gives
     */
    private record Value(Kind kind, State state, String ref, String message, Value awaited) {
        static final Value NONE = new Value(Kind.NONE, null, null, null, null);
        static Value handle(State state) { return new Value(Kind.HANDLE, state, null, null, null); }
        static Value wrapped(State state) { return new Value(Kind.WRAPPED, state, null, null, null); }
        Value as(Kind next) { return new Value(next, state, ref, message, null); }
        Value heldBy(String local) { return new Value(kind, state, local, message, awaited); }
        boolean open() { return kind != Kind.NONE; }
        String missing() {
            return switch (kind) {
                case STEP, ANSWERED, PAIR -> "E_PROTOCOL_REPLY_REQUIRED: the answer of a step and its next handle must be taken";
                case CALL -> "E_PROTOCOL_TERMINAL_INCOMPLETE: a call that takes or gives a protocol handle must be awaited at once";
                default -> "E_PROTOCOL_TERMINAL_INCOMPLETE: a conversation must be completed or aborted";
            };
        }
    }

    private static final class Binding {
        final String name;
        final Value value;
        final int function;
        /** The class of an ordinary local, if its declaration says it. */
        final String type;
        Binding(String name, Value value, int function, String type) {
            this.name = name;
            this.value = value;
            this.function = function;
            this.type = type;
        }
    }

    private static final class Loop {
        final int scopes;
        final Set<Binding> entry;
        Set<Binding> afterBreaks;
        Loop(int scopes, Set<Binding> entry) {
            this.scopes = scopes;
            this.entry = entry;
        }
    }

    /** A function or a method of this file. */
    private record Callee(Ast.Decl function, Ast.MethodDecl method, List<Value> parameters, Value result,
                          Ast.TypeRef returnType, boolean suspends) {
        boolean handles() { return result.open() || parameters.stream().anyMatch(Value::open); }
    }

    private final Map<String, ActorProtocolTypestateV1.Protocol> protocols = new HashMap<>();
    /** The protocol of each actor of this file. */
    private final Map<String, ActorProtocolTypestateV1.Protocol> actors = new LinkedHashMap<>();
    private final IdentityHashMap<Object, Object> replaced = new IdentityHashMap<>();
    private final IdentityHashMap<Ast.Stmt, List<Ast.Stmt>> statements = new IdentityHashMap<>();
    private final Map<String, String> steps = new LinkedHashMap<>();
    private final Map<String, List<Callee>> functions = new HashMap<>();
    /** By name only: no other file can name the actor, so no other method can take one of its handles. */
    private final Map<String, List<Callee>> methods = new HashMap<>();

    private final Deque<Map<String, Binding>> scopes = new ArrayDeque<>();
    private Set<Binding> open = identitySet();
    /** Everything used up so far, on any way. */
    private Set<Binding> used = identitySet();
    /** What the catch around this place knows to be open. */
    private Set<Binding> caught;
    private Loop loop;
    private int function, names, exits;
    private boolean reachable = true;
    private Value returns = Value.NONE;

    private ProtocolSessions(ActorProtocolTypestateV1.Catalog catalog) {
        for (ActorProtocolTypestateV1.Protocol protocol : catalog.protocols()) protocols.put(protocol.name(), protocol);
        for (ActorProtocolTypestateV1.ActorBinding binding : catalog.actorBindings())
            actors.put(binding.actor(), protocols.get(binding.protocol()));
    }

    static boolean admits(ActorProtocolTypestateV1.Catalog catalog) {
        return catalog.protocols().stream().flatMap(protocol -> protocol.transitions().stream())
                .allMatch(step -> step.mode() == ActorProtocolTypestateV1.Mode.UNARY && step.parameterType() == null);
    }

    private static IllegalArgumentException error(String code, String why) {
        return new IllegalArgumentException("E_PROTOCOL_" + code + ": " + why);
    }

    // ---- the actor ------------------------------------------------------

    /**
     * The same file without its protocols. Each actor that implements one is a serial actor which receives the messages
     * of its mail and sends the answers of its protocol.
     */
    static List<Token> expand(ActorProtocolTypestateV1.Catalog catalog, List<Token> tokens) {
        Map<String, ActorProtocolTypestateV1.Protocol> known = new HashMap<>();
        for (ActorProtocolTypestateV1.Protocol protocol : catalog.protocols()) known.put(protocol.name(), protocol);
        List<Token> result = new ArrayList<>(ActorProtocolTypestateV1.withoutProtocols(tokens));
        Set<String> bound = new LinkedHashSet<>();
        for (ActorProtocolTypestateV1.ActorBinding binding : catalog.actorBindings()) bound.add(binding.actor());
        for (int at = 1; at + 4 < result.size(); at++) {
            if (result.get(at).type() != ACTOR || result.get(at + 1).type() != IDENT || result.get(at + 2).type() != IMPLEMENTS) continue;
            ActorProtocolTypestateV1.Protocol protocol = known.get(result.get(at + 3).lexeme());
            if (protocol == null) {
                String name = result.get(at + 3).lexeme();
                for (int other = 1; other < result.size() && name != null; other++)
                    if (other != at + 3 && result.get(other).lexeme().equals(name)) name = null; // an interface
                if (name != null) throw new IllegalArgumentException("E_TYPE: this file has no protocol or interface " + name);
                continue;
            }
            String actor = result.get(at + 1).lexeme();
            // Only the actors of the catalog have their clients checked.
            if (!bound.remove(actor)) throw error("HANDLE", "actor " + actor + " has no protocol binding");
            if (result.get(at + 4).type() != AS)
                throw error("HANDLE", "actor " + actor + " has the contract of its protocol, and no other");
            List<Token> header = new ArrayList<>(List.of(result.get(at), result.get(at + 1)));
            Token place = result.get(at + 3);
            List<String> mail = mail(result, at + 5, actor);
            Set<String> asked = new LinkedHashSet<>(), answers = new LinkedHashSet<>();
            for (ActorProtocolTypestateV1.Transition step : protocol.transitions()) {
                asked.add(step.message());
                answers.add(step.responseType());
            }
            if (!asked.equals(Set.copyOf(mail)))
                throw error("STATE", "actor " + actor + " must receive exactly the messages of " + protocol.name() + ": " + String.join(" | ", asked));
            types(header, place, "receives", mail);
            types(header, place, "sends", answers);
            int from = at;
            while (result.get(from - 1).type() == SHARED || result.get(from - 1).lexeme().equals("serial")) from--;
            header.addFirst(new Token(IDENT, "serial", place.line(), place.column()));
            result.subList(from, at + 4).clear();
            result.addAll(from, header);
            at = from + header.size();
        }
        if (!bound.isEmpty())
            throw error("HANDLE", "actor " + bound.iterator().next() + " needs a header such as `actor Name implements Protocol as`");
        return result;
    }

    /** The types of {@code receive(ActorMail<A | B> mail)}. */
    private static List<String> mail(List<Token> tokens, int from, String actor) {
        for (int at = from; at + 4 < tokens.size() && tokens.get(at).type() != DEFINE; at++) {
            if (!tokens.get(at).lexeme().equals("receive") || tokens.get(at + 1).type() != LPAREN
                    || !tokens.get(at + 2).lexeme().equals("ActorMail") || tokens.get(at + 3).type() != LT) continue;
            List<String> result = new ArrayList<>();
            for (at += 4; at + 1 < tokens.size() && tokens.get(at).type() == IDENT; at += 2) {
                result.add(tokens.get(at).lexeme());
                if (tokens.get(at + 1).type() != PIPE) return result;
            }
        }
        throw error("STATE", "actor " + actor + " needs receive(ActorMail<...> mail) for the messages of its protocol");
    }

    private static void types(List<Token> header, Token place, String word, Iterable<String> names) {
        header.add(new Token(IDENT, word, place.line(), place.column()));
        boolean first = true;
        for (String name : names) {
            if (!first) header.add(new Token(PIPE, "|", place.line(), place.column()));
            header.add(new Token(IDENT, name, place.line(), place.column()));
            first = false;
        }
    }

    // ---- the file -------------------------------------------------------

    /** Checks the clients of a parsed file and gives the program without handles. */
    static Ast.Program lower(ActorProtocolTypestateV1.Catalog catalog, Ast.Program program) {
        if (catalog.actorBindings().isEmpty() && !namesHandle(program)) return program;
        return new ProtocolSessions(catalog).lower(program);
    }

    private static boolean namesHandle(Object node) {
        if (node instanceof Ast.TypeRef type && type.name().equals(HANDLE)) return true;
        if (node instanceof List<?> many) return many.stream().anyMatch(ProtocolSessions::namesHandle);
        return isNode(node) && children(node).stream().anyMatch(ProtocolSessions::namesHandle);
    }

    private Ast.Program lower(Ast.Program program) {
        for (Ast.ExportDecl exported : program.exports())
            if (actors.containsKey(exported.name()))
                throw error("SPAWN", "actor " + exported.name() + " and its handles stay in this file");
        List<Ast.ModuleDecl> modules = new ArrayList<>();
        for (Ast.ModuleDecl module : program.modules()) modules.add(module(module));
        Ast.Program checked = new Ast.Program(program.namespace(), program.imports(), modules, program.exports(), program.constants());
        Ast.Program result = (Ast.Program) ExtensionMethods.replaceNodes(checked, replaced, statements);
        refuseKept(result);
        return result;
    }

    private Ast.ModuleDecl module(Ast.ModuleDecl module) {
        List<Ast.Decl> declarations = new ArrayList<>();
        Map<String, Ast.ClassDecl> classes = new HashMap<>();
        functions.clear();
        methods.clear();
        steps.clear();
        for (Ast.Decl declared : module.declarations())
            if (declared instanceof Ast.ClassDecl klass) classes.put(klass.name(), klass);
        for (Ast.Decl declared : module.declarations()) {
            if (declared instanceof Ast.ClassDecl actor && actors.containsKey(actor.name())) {
                checkAnswers(actor, actors.get(actor.name()), classes);
                declared = asPrivate(actor);
            } else if (declared instanceof Ast.FunctionDecl function) {
                Callee callee = signature(function.name(), function, null, function.parameters(), function.returnType(),
                        function.visibility(), function.async() || function.suspends(), function.generator());
                functions.computeIfAbsent(function.name(), ignored -> new ArrayList<>()).add(callee);
            } else if (declared instanceof Ast.ClassDecl klass && klass.actorKind() == Ast.ActorKind.NONE) {
                for (Ast.MethodDecl method : klass.methods()) {
                    Callee callee = signature(klass.name() + "." + method.name(), null, method, method.parameters(), method.returnType(),
                            klass.visibility(), method.async() || method.suspends(), false);
                    methods.computeIfAbsent(method.name(), ignored -> new ArrayList<>()).add(callee);
                }
            }
            declarations.add(declared);
        }
        for (Ast.Decl declared : module.declarations()) scan(declared);
        for (Map.Entry<String, String> step : steps.entrySet()) declarations.add(named(step.getValue(), step.getKey()));
        return new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(), declarations, module.visibility());
    }

    private static Ast.ClassDecl asPrivate(Ast.ClassDecl actor) {
        return new Ast.ClassDecl(actor.name(), Ast.Visibility.PRIVATE, actor.isAbstract(), actor.actorKind(), actor.genericParameters(),
                actor.parents(), actor.interfaces(), actor.fields(), actor.constructor(), actor.methods(), actor.actorConcurrency(),
                actor.sealedStateFields(), dev.oreslang.ast.ProtocolActor.mark(actor.annotations()),
                actor.actorMessageContract(), actor.migrations());
    }

    private static void checkAnswers(Ast.ClassDecl actor, ActorProtocolTypestateV1.Protocol protocol, Map<String, Ast.ClassDecl> classes) {
        if (!actor.migrations().isEmpty())
            throw error("STATE", "actor " + actor.name() + " has a protocol, and cannot be upgraded while it runs");
        for (ActorProtocolTypestateV1.Transition step : protocol.transitions()) {
            Ast.ClassDecl message = classes.get(step.message());
            if (message == null) continue; // an imported one: the type checker compares it with the step
            Ast.TypeRef answer = message.interfaces().stream().filter(type -> type.name().equals("UnaryRequest") && type.arguments().size() == 1)
                    .map(type -> type.arguments().getFirst()).findFirst()
                    .orElseThrow(() -> error("REPLY_MISMATCH", step.message() + " must implement UnaryRequest<" + step.responseType() + ">"));
            if (!answer.equals(Ast.TypeRef.simple(step.responseType())))
                throw error("REPLY_MISMATCH", protocol.name() + " replies " + step.responseType() + " to " + step.message()
                        + ", which asks for " + answer.name());
        }
    }

    /** A step: an error stops the actor, because the client has no handle to do it with. */
    private String step(State from, ActorProtocolTypestateV1.Transition step) {
        String name = "$step_" + from.actor + "_" + step.message();
        steps.put(name, """
                susp fnc step(ActorRef<%s> target, rebind %s message): Result<%s, RequestError> {
                  val got = await target.request(take! message);
                  if got.is_err() do stop! target; fi
                  return take! got;
                }
                """.formatted(from.actor, step.message(), step.responseType()));
        return name;
    }

    private static Ast.FunctionDecl named(String source, String name) {
        Ast.FunctionDecl parsed = Parser.parse(source).modules().stream().flatMap(module -> module.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance).map(Ast.FunctionDecl.class::cast)
                .filter(declared -> declared.name().equals("step")).findFirst().orElseThrow();
        return new Ast.FunctionDecl(name, parsed.kind(), parsed.visibility(), parsed.async(), parsed.suspends(), parsed.generator(),
                parsed.structural(), parsed.nonLexical(), parsed.trapped(), parsed.actorKind(), parsed.genericParameters(),
                parsed.parameters(), parsed.returnType(), parsed.annotations(), parsed.body(), parsed.genericSpecs(),
                parsed.effects(), parsed.namedLifetimes());
    }

    // ---- types ----------------------------------------------------------

    /** The handle that {@code type} names, or null. Afterwards the type is that of the actor. */
    private State handle(Ast.TypeRef type) {
        if (type == null || !type.name().equals(HANDLE)) return null;
        if (type.arguments().size() != 3)
            throw error("HANDLE", "a handle has the type " + HANDLE + "<Actor, Protocol, State>");
        String actor = type.arguments().get(0).name(), protocol = type.arguments().get(1).name(), state = type.arguments().get(2).name();
        ActorProtocolTypestateV1.Protocol found = actors.get(actor);
        if (found == null || !found.name().equals(protocol))
            throw error("HANDLE", "this file has no actor " + actor + " that implements " + protocol);
        if (!found.states().contains(state)) throw error("STATE", protocol + " has no state " + state);
        replaced.put(type, new Ast.TypeRef("ActorRef", List.of(Ast.TypeRef.simple(actor)), false));
        return new State(actor, found, state);
    }

    private Value typed(Ast.TypeRef type) {
        State direct = handle(type);
        if (direct != null) return Value.handle(direct);
        if (type != null && (type.name().equals("Result") || type.name().equals("Option")) && !type.arguments().isEmpty()) {
            State held = handle(type.arguments().getFirst());
            if (held != null) return Value.wrapped(held);
        }
        return Value.NONE;
    }

    private Callee signature(String name, Ast.FunctionDecl function, Ast.MethodDecl method, List<Ast.Param> formals, Ast.TypeRef result,
                             Ast.Visibility visibility, boolean suspends, boolean generator) {
        List<Value> parameters = new ArrayList<>();
        for (Ast.Param parameter : formals) {
            Value value = typed(parameter.type());
            if (value.kind == Kind.WRAPPED)
                throw error("HANDLE", "parameter `" + parameter.name() + "` must be the handle itself");
            if (value.open() && parameter.receives() != Ast.Param.Receives.REBIND)
                throw error("HANDLE", "parameter `" + parameter.name() + "` of " + name
                        + " would only borrow the handle; write `rebind` in front of its type");
            parameters.add(value);
        }
        Callee callee = new Callee(function, method, parameters, typed(result), result, suspends);
        if (callee.handles() && visibility == Ast.Visibility.PUBLIC)
            throw error("HANDLE", name + " has a handle in its signature and must stay in this file; remove `pub`"
                    + (method == null ? "" : " of its class"));
        if (callee.handles() && generator) throw error("HANDLE", "generator " + name + " cannot take or give a handle");
        return callee;
    }

    /** No type that is left may name a handle, or an actor whose messages need one. */
    private void refuseKept(Object node) {
        if (node instanceof List<?> many) many.forEach(this::refuseKept);
        else if (node instanceof Ast.TypeRef type && type.name().equals(HANDLE))
            throw error("HANDLE", "a protocol handle is a local, a parameter or a result, and cannot be kept anywhere else");
        else if (isNode(node)) children(node).forEach(this::refuseKept);
    }

    private static boolean isNode(Object value) {
        return value instanceof Record && value.getClass().getEnclosingClass() == Ast.class;
    }

    private static List<Object> children(Object node) {
        List<Object> result = new ArrayList<>();
        for (RecordComponent component : node.getClass().getRecordComponents()) {
            try {
                Object value = component.getAccessor().invoke(node);
                if (value instanceof List<?> || isNode(value)) result.add(value);
            } catch (ReflectiveOperationException impossible) {
                throw new IllegalStateException("cannot read syntax tree", impossible);
            }
        }
        return result;
    }

    // ---- functions ------------------------------------------------------

    /** Finds every callable below a declaration and checks it by itself. */
    private void scan(Object node) {
        if (node instanceof List<?> many) many.forEach(this::scan);
        else if (node instanceof Ast.FunctionDecl declared) {
            Callee callee = functions.getOrDefault(declared.name(), List.of()).stream()
                    .filter(known -> known.function == declared).findFirst().orElse(null);
            function(declared.parameters(), callee == null ? List.of() : callee.parameters,
                    callee == null ? Value.NONE : callee.result, declared.body(), null);
        } else if (node instanceof Ast.MethodDecl declared) {
            Callee callee = methods.getOrDefault(declared.name(), List.of()).stream()
                    .filter(known -> known.method == declared).findFirst().orElse(null);
            function(declared.parameters(), callee == null ? List.of() : callee.parameters,
                    callee == null ? Value.NONE : callee.result, declared.body(), null);
        }
        else if (node instanceof Ast.ConstructorDecl declared) function(declared.parameters(), List.of(), Value.NONE, declared.body(), null);
        else if (node instanceof Ast.Expr initializer) function(List.of(), List.of(), Value.NONE, null, initializer);
        else if (isNode(node) && !(node instanceof Ast.TypeRef)) children(node).forEach(this::scan);
    }

    private void function(List<Ast.Param> parameters, List<Value> handles, Value result, List<Ast.Stmt> body, Ast.Expr expression) {
        Set<Binding> outerOpen = open, outerCaught = caught;
        Loop outerLoop = loop;
        boolean outerReachable = reachable;
        int outerFunction = function;
        Value outerReturns = returns;
        open = identitySet();
        caught = null;
        loop = null;
        reachable = true;
        function = outerFunction + 1;
        returns = result;
        scopes.push(new HashMap<>());
        for (int i = 0; i < parameters.size(); i++)
            define(parameters.get(i).name(), i < handles.size() ? handles.get(i) : Value.NONE,
                    parameters.get(i).type() == null ? null : parameters.get(i).type().name());
        if (body != null) block(body);
        else stays(expr(expression));
        if (reachable) requireClosed(open);
        scopes.pop();
        open = outerOpen;
        caught = outerCaught;
        loop = outerLoop;
        reachable = outerReachable;
        function = outerFunction;
        returns = outerReturns;
    }

    // ---- names ----------------------------------------------------------

    private Binding define(String name, Value value, String type) {
        if (name == null) return null;
        Binding binding = new Binding(name, value, function, type);
        scopes.peek().put(name, binding);
        if (value.open()) open.add(binding);
        return binding;
    }

    /** A name inside a condition has no scope here, so it must not hide a handle. */
    private void namesNoConversation(String name) {
        if (name != null && lookup(name) instanceof Binding hidden && hidden.value.open())
            throw error("HANDLE", "`" + name + "` is already the name of a conversation");
    }

    private Binding lookup(String name) {
        for (Map<String, Binding> scope : scopes) {
            Binding found = scope.get(name);
            if (found != null) return found;
        }
        return null;
    }

    private static Set<Binding> identitySet() { return Collections.newSetFromMap(new IdentityHashMap<>()); }

    private static Set<Binding> copy(Set<Binding> source) {
        Set<Binding> result = identitySet();
        result.addAll(source);
        return result;
    }

    /** A local that holds a handle or a step, if {@code expression} is its name. */
    private Binding held(Ast.Expr expression) {
        if (!(expression instanceof Ast.NameExpr name)) return null;
        Binding binding = lookup(name.name());
        if (binding == null || !binding.value.open()) return null;
        if (binding.function != function)
            throw error("HANDLE", "a task, a lambda or a defer cannot take `" + binding.name
                    + "`; the function that holds a handle also ends the conversation");
        return binding;
    }

    private Value use(Binding binding) {
        if (reachable && !open.remove(binding))
            throw new IllegalArgumentException("E_MOVED: `" + binding.name + "` has already been used; a protocol handle and a step are used once");
        used.add(binding);
        return binding.value;
    }

    private static boolean isTake(Ast.Expr expression) {
        return expression instanceof Ast.RuntimeCallExpr taken && taken.operation().equals("take") && taken.arguments().size() == 1;
    }

    private void requireClosed(Iterable<Binding> leaving) {
        for (Binding binding : leaving)
            if (open.contains(binding))
                throw new IllegalArgumentException(binding.value.missing() + " on every path, and `" + binding.name + "` is not");
    }

    private static void stays(Value value) {
        if (value.kind == Kind.HANDLE || value.kind == Kind.WRAPPED)
            throw error("HANDLE", "a protocol handle can be bound to a local, used, returned or moved into a function, and nothing else");
        if (value.open()) throw new IllegalArgumentException(value.missing());
    }

    // ---- ways -----------------------------------------------------------

    /** One of several ways on. Afterwards {@code join} requires that all have the same open handles. */
    private final class Branches {
        private final Set<Binding> entry = copy(open);
        private final boolean entered = reachable;
        private Set<Binding> out;

        void begin() {
            open = copy(entry);
            reachable = entered;
        }

        void end() {
            if (!reachable) return;
            if (out == null) out = copy(open);
            else requireSame(out, open);
        }

        void run(Runnable way) {
            begin();
            way.run();
            end();
        }

        void join() {
            reachable = out != null;
            open = out != null ? out : identitySet();
        }
    }

    private static void requireSame(Set<Binding> one, Set<Binding> other) {
        for (Set<Binding> side : List.of(one, other))
            for (Binding binding : side)
                if (!one.contains(binding) || !other.contains(binding))
                    throw new IllegalArgumentException(binding.value.missing() + " on every path, and `" + binding.name + "` is only on some");
    }

    private void maybe(Runnable way) {
        Branches ways = new Branches();
        ways.run(() -> { });
        ways.run(way);
        ways.join();
    }

    private void block(List<Ast.Stmt> body) {
        scopes.push(new HashMap<>());
        for (Ast.Stmt statement : body) statement(statement);
        leaveScope();
    }

    private void leaveScope() {
        if (reachable) requireClosed(scopes.peek().values());
        open.removeAll(scopes.peek().values());
        scopes.pop();
    }

    // ---- statements -----------------------------------------------------

    private Ast.Stmt local(String name, Ast.Expr value) {
        return new Ast.BindingStmt(Ast.BindingKind.VAL, null, name, value);
    }

    private static Ast.Expr take(String name) { return new Ast.RuntimeCallExpr("take", List.of(new Ast.NameExpr(name))); }

    private void statement(Ast.Stmt statement) {
        switch (statement) {
            case Ast.BindingStmt binding -> binding(binding);
            case Ast.DestructureStmt parts -> destructure(parts);
            case Ast.ExprStmt effect -> effect(effect);
            case Ast.ReturnStmt returned -> {
                if (returned.value() != null) giveBack(returned.value());
                if (reachable) requireClosed(here());
                reachable = false;
                exits++;
            }
            case Ast.BreakStmt ignored -> {
                leaveLoop();
                if (loop != null && reachable) {
                    if (loop.afterBreaks == null) loop.afterBreaks = outside();
                    else requireSame(loop.afterBreaks, outside());
                }
                reachable = false;
                exits++;
            }
            case Ast.ContinueStmt ignored -> {
                leaveLoop();
                if (loop != null && reachable) requireAgain(outside());
                reachable = false;
                exits++;
            }
            case Ast.BlockStmt inner -> block(inner.body());
            case Ast.TaskScopeStmt scope -> {
                if (scope.deadlineMillis() != null) stays(expr(scope.deadlineMillis()));
                block(scope.body());
            }
            case Ast.UsingTelemetrySpanStmt span -> {
                stays(expr(span.name()));
                block(span.body());
            }
            // It runs later, so it is like a function of its own.
            case Ast.DeferStmt deferred -> function(List.of(), List.of(), Value.NONE, null, deferred.expression());
            case Ast.IfStmt conditional -> {
                Branches ways = new Branches();
                Set<Binding> untilHere = copy(open);
                for (Ast.IfBranch branch : conditional.branches()) {
                    open = copy(untilHere);
                    stays(expr(branch.condition()));
                    untilHere = copy(open);
                    block(branch.body());
                    ways.end();
                    reachable = ways.entered;
                }
                open = untilHere;
                block(conditional.elseBody());
                ways.end();
                ways.join();
            }
            case Ast.MatchStmt match -> match(match);
            case Ast.SwitchStmt choice -> {
                stays(expr(choice.subject()));
                Branches ways = new Branches();
                for (Ast.SwitchCase one : choice.cases()) ways.run(() -> block(one.body()));
                ways.run(() -> block(choice.defaultBody()));
                ways.join();
            }
            case Ast.TryStmt attempted -> attempt(attempted);
            case Ast.LoopStmt endless -> repeat(null, () -> block(endless.body()), false);
            case Ast.DoWhileStmt repeated -> repeat(null, () -> { block(repeated.body()); stays(expr(repeated.condition())); }, true);
            case Ast.ForStmt counted -> {
                scopes.push(new HashMap<>());
                if (counted.initializer() != null) statement(counted.initializer());
                if (statements.containsKey(counted.initializer()))
                    throw error("HANDLE", "start the conversation before the loop, and not in its header");
                // Each back-edge reaches the condition before it reaches the body.
                // A condition can transfer a handle to a helper even when it returns bool.
                Set<Binding> beforeTest = copy(open);
                if (counted.condition() != null) stays(expr(counted.condition()));
                repeat(null, () -> {
                    block(counted.body());
                    if (counted.update() != null) stays(expr(counted.update()));
                }, counted.condition() != null, beforeTest);
                leaveScope();
            }
            case Ast.ForOfStmt each -> {
                stays(expr(each.iterable()));
                repeat(each.bindingName(), () -> block(each.body()), true);
            }
            default -> unknown(statement);
        }
    }

    /** The open handles of this function. */
    private List<Binding> here() { return open.stream().filter(binding -> binding.function == function).toList(); }

    private void binding(Ast.BindingStmt binding) {
        Value declared = typed(binding.declaredType());
        Value value = binding.initializer() == null ? Value.NONE : given(binding.initializer());
        if (declared.open() && !declared.equals(value)) throw mismatch(declared, value);
        String type = binding.declaredType() != null ? binding.declaredType().name()
                : binding.initializer() == null ? null : classOf(binding.initializer());
        switch (value.kind) {
            case NONE, HANDLE, WRAPPED -> { }
            case CALL -> throw new IllegalArgumentException(value.missing());
            // The actor stays with the step, whatever happens to the local of the old handle.
            case STEP, ANSWERED, PAIR -> {
                String actor = "$actor_" + names++;
                statements.put(binding, List.of(local(actor, new Ast.NameExpr(value.ref)),
                        new Ast.BindingStmt(binding.kind(), null, binding.name(), value.kind == Kind.STEP
                                ? ((Ast.CallExpr) binding.initializer()).arguments().getFirst() : binding.initializer(),
                                binding.mutableReferent())));
                value = value.heldBy(actor);
            }
        }
        define(binding.name(), value, value.open() ? null : type);
    }

    private static IllegalArgumentException mismatch(Value expected, Value found) {
        return error("HANDLE", "expected " + (expected.open() ? expected.state : "no protocol handle") + ", found "
                + (found.state != null ? found.state : "another value"));
    }

    private void destructure(Ast.DestructureStmt parts) {
        Value pair = expr(parts.initializer());
        if (!pair.open()) {
            for (Ast.DestructureBinding part : parts.bindings()) define(part.name(), Value.NONE, null);
            return;
        }
        if (pair.kind != Kind.PAIR) stays(pair);
        List<Ast.DestructureBinding> names = parts.bindings();
        if (names.size() != 2 || names.stream().anyMatch(Ast.DestructureBinding::rest))
            throw error("REPLY_REQUIRED", "a step gives two values, as in `val (answer, next) = (await handle.call(message))?;`");
        Ast.DestructureBinding answer = names.get(0), next = names.get(1);
        if (next.name() == null || next.name().equals("_"))
            throw error("TERMINAL_INCOMPLETE", "a conversation must be completed or aborted, and the next handle has no name");
        boolean unnamed = answer.name() == null || answer.name().equals("_");
        // The names of a pair are not there yet when its value is computed.
        statements.put(parts, List.of(
                new Ast.BindingStmt(unnamed ? Ast.BindingKind.VAL : answer.kind(), null, unnamed ? "$answer_" + names() : answer.name(),
                        pairValue(parts.initializer()), unnamed || answer.mutableReferent()),
                new Ast.BindingStmt(next.kind(), null, next.name(), new Ast.NameExpr(pair.ref), next.mutableReferent())));
        if (!unnamed) define(answer.name(), Value.NONE, null);
        define(next.name(), Value.handle(pair.state), null);
    }

    private int names() { return names++; }

    /** {@code take! pair} holds only the answer now, which may be a value that is copied. */
    private static Ast.Expr pairValue(Ast.Expr pair) { return pair; }

    private void effect(Ast.ExprStmt effect) {
        if (effect.expression() instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && Set.of("complete_protocol", "abort_protocol").contains(member.member())
                && held(member.receiver()) instanceof Binding binding && binding.value.kind == Kind.HANDLE) {
            State state = binding.value.state;
            if (!call.arguments().isEmpty()) throw error("HANDLE", member.member() + " takes no arguments");
            if (member.member().equals("complete_protocol") && !state.terminal())
                throw error("TERMINAL_INCOMPLETE", "state " + state.name + " of " + state.actor + " is not terminal");
            if (member.member().equals("abort_protocol") && state.terminal())
                throw error("STATE", state.actor + " is in its terminal state " + state.name + ": use complete_protocol()");
            use(binding);
            statements.put(effect, List.of(new Ast.ExprStmt(
                    new Ast.RuntimeCallExpr("$actor_graceful_stop", List.of(new Ast.NameExpr(binding.name))))));
            return;
        }
        if (effect.expression() instanceof Ast.AssignExpr set && held(set.target()) instanceof Binding target) {
            Value value = given(set.value());
            if (target.value.kind != Kind.HANDLE || !target.value.equals(value)) throw mismatch(target.value, value);
            if (reachable && open.contains(target))
                throw new IllegalArgumentException(target.value.missing() + " before `" + target.name + "` gets another one");
            open.add(target);
            // To the catch around this, the old handle has moved.
            if (caught != null) caught.remove(target);
            return;
        }
        Value value = expr(effect.expression());
        if (value.open()) throw new IllegalArgumentException(value.missing());
        // The place that threw the error has answered for its conversations.
        if (isPassOn(effect)) reachable = false;
        else if (effect.expression() instanceof Ast.RuntimeCallExpr runtime) leaves(runtime.operation());
    }

    /**
     * An exception may not leave a conversation open. What the code after a catch still sees may be ended there. Nothing
     * catches a {@code raise!}, and a {@code panic!} ends the program or the actor.
     */
    private void leaves(String operation) {
        switch (operation) {
            case "throw", "$caught_rethrow", "raise" -> {
                if (reachable) for (Binding binding : here())
                    if (operation.equals("raise") || caught == null || !caught.contains(binding))
                        throw new IllegalArgumentException(binding.value.missing() + " before the exception, and `" + binding.name + "` is not");
                reachable = false;
            }
            case "panic" -> reachable = false;
            default -> { }
        }
    }

    private void giveBack(Ast.Expr result) {
        Value value = result instanceof Ast.NameExpr && held(result) instanceof Binding whole && whole.value.kind == Kind.HANDLE
                ? use(whole) : null;
        if (value == null && returns.kind == Kind.WRAPPED && result instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.NameExpr wrap && Set.of("Ok", "Some").contains(wrap.name()) && call.arguments().size() == 1) {
            Ast.Expr inner = call.arguments().getFirst();
            Value held = held(inner) instanceof Binding whole ? use(whole) : expr(inner);
            value = held.kind == Kind.HANDLE ? held.as(Kind.WRAPPED) : held;
            if (!value.open()) throw mismatch(returns, value);
        }
        if (value == null) value = expr(result);
        if (value.open() && !value.equals(returns)) {
            if (value.kind == Kind.HANDLE || value.kind == Kind.WRAPPED) throw mismatch(returns, value);
            stays(value);
        }
    }

    private Set<Binding> outside() {
        Set<Binding> result = copy(open);
        int inside = scopes.size() - loop.scopes;
        for (Map<String, Binding> scope : scopes) {
            if (inside-- <= 0) break;
            result.removeAll(scope.values());
        }
        return result;
    }

    private void leaveLoop() {
        if (loop == null || !reachable) return;
        int inside = scopes.size() - loop.scopes;
        for (Map<String, Binding> scope : scopes) {
            if (inside-- <= 0) break;
            requireClosed(scope.values());
        }
    }

    /** The next round starts as the first one did. */
    private void requireAgain(Set<Binding> after) {
        for (Binding binding : loop.entry)
            if (!after.contains(binding))
                throw new IllegalArgumentException("E_MOVED: `" + binding.name + "` is used up inside a loop that may run again");
        for (Binding binding : after)
            if (!loop.entry.contains(binding))
                throw new IllegalArgumentException(binding.value.missing() + " before the next round, and `" + binding.name + "` is not");
    }

    private void repeat(String name, Runnable body, boolean endsByItself) {
        repeat(name, body, endsByItself, copy(open));
    }

    private void repeat(String name, Runnable body, boolean endsByItself, Set<Binding> beforeTest) {
        Loop outer = loop;
        // A false test leaves the post-condition set. A break must agree with
        // that set, while continue and fallthrough must restore beforeTest.
        Set<Binding> entry = copy(open);
        boolean entered = reachable;
        loop = new Loop(scopes.size(), beforeTest);
        scopes.push(new HashMap<>());
        define(name, Value.NONE, null);
        body.run();
        scopes.pop();
        if (reachable) requireAgain(open);
        Loop ended = loop;
        loop = outer;
        if (endsByItself && entered && ended.afterBreaks != null) requireSame(entry, ended.afterBreaks);
        open = endsByItself ? entry : ended.afterBreaks != null ? ended.afterBreaks : identitySet();
        reachable = entered && (endsByItself || ended.afterBreaks != null);
    }

    /** What the parser adds after the typed clauses of a `try`: throws the error again. */
    private static boolean isPassOn(Ast.Stmt statement) {
        return statement instanceof Ast.ExprStmt effect && effect.expression() instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("throw") && runtime.arguments().equals(List.of(new Ast.NameExpr("$caught")));
    }

    /** Whether some error reaches no clause. Clauses are a chain of `if $caught is T name … else …`, and every error is an Error. */
    private static boolean passesOn(List<Ast.Stmt> clauses) {
        return clauses.size() == 1 && (isPassOn(clauses.getFirst()) || clauses.getFirst() instanceof Ast.IfStmt chain
                && chain.branches().size() == 1 && chain.branches().getFirst().condition() instanceof Ast.TypeTestExpr test
                && test.value().equals(new Ast.NameExpr("$caught")) && !test.targetType().equals(Ast.TypeRef.simple("Error"))
                && passesOn(chain.elseBody()));
    }

    private void attempt(Ast.TryStmt attempted) {
        Set<Binding> outerCaught = caught, usedBefore = used;
        int exitsBefore = exits;
        Branches ways = new Branches();
        boolean passesOn = attempted.hasCatch() && passesOn(attempted.catchBody());
        // An error that no clause takes goes to the `try` around this one.
        if (attempted.hasCatch() && !passesOn) caught = copy(open);
        used = identitySet();
        ways.run(() -> block(attempted.body()));
        Set<Binding> gone = used;
        used = usedBefore;
        used.addAll(gone);
        caught = outerCaught;
        if (attempted.hasCatch()) {
            ways.run(() -> {
                // What the body had used up may be gone when an exception arrives.
                open.removeAll(gone);
                scopes.push(new HashMap<>());
                define(attempted.errorName(), Value.NONE, null);
                block(attempted.catchBody());
                leaveScope();
            });
        }
        ways.join();
        if (attempted.finallyBody().isEmpty()) return;
        boolean after = reachable;
        Set<Binding> before = copy(open);
        reachable = true;
        block(attempted.finallyBody());
        if (exits != exitsBefore || !after || !before.equals(open)) {
            // It also runs on ways where the handle is already gone.
            for (Binding binding : before)
                if (!open.contains(binding) && (exits != exitsBefore || !after))
                    throw error("TERMINAL_INCOMPLETE", "`" + binding.name + "` is ended in a finally that also runs after it is gone");
        }
        reachable &= after;
    }

    // ---- match ----------------------------------------------------------

    /** What {@code Ok(name)} or {@code Some(name)} binds; null for another pattern. */
    private static String taken(Ast.Pattern pattern) {
        return pattern instanceof Ast.ConstructorPattern constructor && Set.of("Ok", "Some").contains(constructor.constructor())
                && constructor.arguments().size() == 1
                && constructor.arguments().getFirst() instanceof Ast.BindingPattern name ? name.name() : null;
    }

    private void arm(Value subject, Ast.Pattern pattern, boolean taken, Ast.Expr guard, Runnable body) {
        scopes.push(new HashMap<>());
        patternNames(pattern);
        if (subject.open()) {
            String name = taken(pattern);
            if (name != null && !name.equals("_") && guard == null) {
                define(name, subject.kind == Kind.WRAPPED ? Value.handle(subject.state) : subject.as(Kind.PAIR), null);
            } else if (!taken && !(pattern instanceof Ast.ConstructorPattern failed && Set.of("Err", "None").contains(failed.constructor()))) {
                throw new IllegalArgumentException(subject.missing() + ", and this arm can drop it; take it with `on "
                        + (subject.kind == Kind.WRAPPED ? "Ok(handle)" : "Ok(step)") + "`");
            }
        }
        if (guard != null) stays(expr(guard));
        body.run();
        leaveScope();
    }

    private Value subject(Ast.Expr expression) {
        Value subject = expr(expression);
        if (subject.kind != Kind.NONE && subject.kind != Kind.WRAPPED && subject.kind != Kind.ANSWERED) stays(subject);
        if (subject.kind == Kind.ANSWERED && !isTake(expression))
            throw error("REPLY_REQUIRED", "give the result of the step a name, and match `take!` of that name");
        return subject;
    }

    private void match(Ast.MatchStmt match) {
        Value subject = subject(match.subject());
        Branches ways = new Branches();
        boolean handleTaken = false;
        for (Ast.MatchArm arm : match.arms()) {
            boolean taken = handleTaken;
            ways.run(() -> arm(subject, arm.pattern(), taken, arm.guard(), () -> block(arm.body())));
            handleTaken |= taken(arm.pattern()) != null && arm.guard() == null;
        }
        ways.join();
    }

    private void patternNames(Object pattern) {
        if (pattern instanceof Ast.BindingPattern name) define(name.name(), Value.NONE, null);
        else if (pattern instanceof Ast.TypePattern typed) define(typed.binding(), Value.NONE, typed.type() == null ? null : typed.type().name());
        else if (pattern instanceof List<?> many) many.forEach(this::patternNames);
        else if (isNode(pattern) && !(pattern instanceof Ast.TypeRef)) children(pattern).forEach(this::patternNames);
    }

    // ---- expressions ----------------------------------------------------

    /** The class that an expression makes or names, as far as it can be seen without types. */
    private String classOf(Ast.Expr expression) {
        return switch (expression) {
            case Ast.NewExpr made -> made.type().name();
            case Ast.NameExpr name -> lookup(name.name()) instanceof Binding binding ? binding.type : null;
            case Ast.RuntimeCallExpr taken when isTake(taken) -> classOf(taken.arguments().getFirst());
            case Ast.CallExpr call when call.callee() instanceof Ast.NameExpr name && functions.getOrDefault(name.name(), List.of()).size() == 1 ->
                    functions.get(name.name()).getFirst().returnType instanceof Ast.TypeRef type ? type.name() : null;
            default -> null;
        };
    }

    /** What is bound or set: {@code take! name}, or a new value. */
    private Value given(Ast.Expr expression) {
        if (held(expression) instanceof Binding binding)
            throw error("HANDLE", "write `take! " + binding.name + "` to move it");
        return expr(expression);
    }

    private Value expr(Ast.Expr expression) {
        switch (expression) {
            case Ast.NameExpr name -> {
                if (held(name) instanceof Binding binding)
                    throw error(binding.value.kind == Kind.HANDLE || binding.value.kind == Kind.WRAPPED ? "HANDLE" : "REPLY_REQUIRED",
                            "`" + binding.name + "` can only be used or moved with `take!`, and not kept or lent");
                return Value.NONE;
            }
            case Ast.TypeTestExpr test -> {
                stays(expr(test.value()));
                namesNoConversation(test.binding());
                return Value.NONE;
            }
            case Ast.PatternTestExpr test -> {
                stays(expr(test.value()));
                scopes.push(new HashMap<>());
                patternNames(test.pattern());
                scopes.pop().keySet().forEach(this::namesNoConversation);
                return Value.NONE;
            }
            case Ast.AwaitExpr awaited -> { return await(awaited); }
            case Ast.RuntimeCallExpr runtime -> { return runtime(runtime); }
            case Ast.CallExpr call -> { return call(call); }
            case Ast.ConditionalExpr choice -> {
                stays(expr(choice.condition()));
                Branches ways = new Branches();
                ways.run(() -> stays(expr(choice.whenTrue())));
                ways.run(() -> stays(expr(choice.whenFalse())));
                ways.join();
                return Value.NONE;
            }
            case Ast.BinaryExpr binary -> {
                stays(expr(binary.left()));
                if (Set.of("&&", "||", "and", "or", "??").contains(binary.operator())) maybe(() -> stays(expr(binary.right())));
                else stays(expr(binary.right()));
                return Value.NONE;
            }
            case Ast.LambdaExpr lambda -> {
                function(lambda.parameters(), List.of(), Value.NONE, lambda.blockBody(), lambda.expressionBody());
                return Value.NONE;
            }
            case Ast.TaskExpr task -> {
                function(List.of(), List.of(), Value.NONE, task.body(), null);
                return Value.NONE;
            }
            case Ast.MatchExpr match -> {
                Value subject = subject(match.subject());
                Branches ways = new Branches();
                boolean handleTaken = false;
                for (Ast.MatchValueArm arm : match.arms()) {
                    boolean taken = handleTaken;
                    ways.run(() -> arm(subject, arm.pattern(), taken, arm.guard(), () -> {
                        for (Ast.Stmt statement : arm.prefixStatements()) statement(statement);
                        stays(expr(arm.value()));
                    }));
                    handleTaken |= taken(arm.pattern()) != null && arm.guard() == null;
                }
                ways.join();
                return Value.NONE;
            }
            default -> {
                unknown(expression);
                return Value.NONE;
            }
        }
    }

    private Value await(Ast.AwaitExpr awaited) {
        if (held(awaited.expression()) instanceof Binding step && step.value.kind == Kind.STEP) {
            use(step);
            replaced.put(awaited, new Ast.AwaitExpr(new Ast.CallExpr(new Ast.NameExpr(step.value.message),
                    List.of(new Ast.NameExpr(step.value.ref), take(step.name)))));
            return step.value.as(Kind.ANSWERED);
        }
        if (awaited.expression() instanceof Ast.RuntimeCallExpr spawn && spawn.operation().equals("spawn")
                && spawned(spawn) instanceof State state) return Value.handle(state);
        Value value = expr(awaited.expression());
        if (value.kind == Kind.STEP) {
            Ast.CallExpr call = (Ast.CallExpr) awaited.expression();
            replaced.put(awaited, new Ast.AwaitExpr(new Ast.CallExpr(new Ast.NameExpr(value.message),
                    List.of(new Ast.NameExpr(value.ref), call.arguments().getFirst()))));
            return value.as(Kind.ANSWERED);
        }
        if (value.kind == Kind.CALL) return value.awaited;
        stays(value);
        return Value.NONE;
    }

    /** The first state of a spawned actor, if it has a protocol. */
    private State spawned(Ast.RuntimeCallExpr spawn) {
        if (!(spawn.arguments().getFirst() instanceof Ast.NewExpr target)) return null;
        String name = target.type().name();
        ActorProtocolTypestateV1.Protocol protocol = actors.get(name);
        if (protocol == null) {
            if (actors.containsKey(name.substring(name.lastIndexOf('.') + 1)))
                throw error("SPAWN", "only the code next to actor " + name + " can spawn it");
            return null;
        }
        for (Ast.Expr argument : target.arguments()) stays(expr(argument));
        for (Ast.Expr option : spawn.arguments().subList(1, spawn.arguments().size())) stays(expr(option));
        return new State(name, protocol, protocol.initial());
    }

    private Value runtime(Ast.RuntimeCallExpr runtime) {
        if (isTake(runtime) && held(runtime.arguments().getFirst()) instanceof Binding binding) return use(binding);
        if (runtime.operation().equals("spawn") && !runtime.arguments().isEmpty() && spawned(runtime) != null)
            throw error("TERMINAL_INCOMPLETE", "the spawn of an actor with a protocol must be awaited at once");
        if (runtime.operation().equals("propagate") && runtime.arguments().size() == 1) {
            Value value = expr(runtime.arguments().getFirst());
            if (value.open() && value.kind != Kind.WRAPPED && value.kind != Kind.ANSWERED) stays(value);
            if (reachable) requireClosed(here());
            exits++;
            return unwrapped(value);
        }
        for (Ast.Expr argument : runtime.arguments()) stays(expr(argument));
        return Value.NONE;
    }

    private static Value unwrapped(Value value) {
        return switch (value.kind) {
            case WRAPPED -> Value.handle(value.state);
            case ANSWERED -> value.as(Kind.PAIR);
            default -> Value.NONE;
        };
    }

    private Value call(Ast.CallExpr call) {
        call.typeArguments().forEach(this::refuseKept);
        if (call.callee() instanceof Ast.MemberExpr member) {
            if (held(member.receiver()) instanceof Binding binding) return member(call, member.member(), binding);
            Value receiver = expr(member.receiver());
            if (receiver.kind == Kind.WRAPPED || receiver.kind == Kind.ANSWERED) {
                if (member.member().equals("unwrap") && call.arguments().isEmpty()) return unwrapped(receiver);
                throw new IllegalArgumentException(receiver.missing() + "; give the result a name before looking at it");
            }
            if (receiver.kind == Kind.HANDLE) throw error("HANDLE", "give the protocol handle a name first");
            stays(receiver);
            List<Callee> known = methods.getOrDefault(member.member(), List.of());
            if (known.stream().anyMatch(Callee::handles)) return callee(call, member.member(), known);
        } else if (call.callee() instanceof Ast.NameExpr name && lookup(name.name()) == null) {
            List<Callee> known = functions.getOrDefault(name.name(), List.of());
            if (known.stream().anyMatch(Callee::handles)) return callee(call, name.name(), known);
        } else {
            stays(expr(call.callee()));
        }
        for (Ast.Expr argument : call.arguments()) stays(expr(argument));
        return Value.NONE;
    }

    private Value callee(Ast.CallExpr call, String name, List<Callee> known) {
        if (known.size() != 1) throw error("HANDLE", name + " has a handle in its signature, and this file has another function or method with that name");
        Callee callee = known.getFirst();
        if (callee.parameters.size() != call.arguments().size())
            throw error("HANDLE", "function " + name + " takes " + callee.parameters.size() + " arguments");
        for (int i = 0; i < callee.parameters.size(); i++) {
            Ast.Expr argument = call.arguments().get(i);
            Value expected = callee.parameters.get(i);
            Value value = expected.open() ? given(argument) : expr(argument);
            if (expected.open() && !expected.equals(value)) throw mismatch(expected, value);
            if (!expected.open()) stays(value);
        }
        return callee.suspends
                ? new Value(Kind.CALL, callee.result.state, null, null, callee.result) : callee.result;
    }

    private Value member(Ast.CallExpr call, String member, Binding binding) {
        Value held = binding.value;
        if ((held.kind == Kind.ANSWERED || held.kind == Kind.WRAPPED) && call.arguments().isEmpty()
                && Set.of("is_ok", "is_err", "is_some", "is_none").contains(member)) {
            if (reachable && !open.contains(binding)) use(binding);
            return Value.NONE;
        }
        if (held.kind != Kind.HANDLE)
            throw new IllegalArgumentException(held.missing() + "; write `(take! " + binding.name + ")." + member + "()` to take it");
        if (!member.equals("call"))
            throw error("HANDLE", "a protocol handle only has call, complete_protocol and abort_protocol, each as a statement or a step");
        State state = held.state;
        if (call.arguments().size() != 1) throw error("HANDLE", "call takes one message");
        Ast.Expr message = call.arguments().getFirst();
        List<ActorProtocolTypestateV1.Transition> possible = state.protocol.transitions().stream()
                .filter(step -> step.from().equals(state.name)).toList();
        String type = classOf(message);
        if (type == null && possible.size() != 1)
            throw error("ILLEGAL_MESSAGE_STATE", "give the message a local with a type before this step of state " + state.name);
        ActorProtocolTypestateV1.Transition step = type == null ? possible.getFirst()
                : possible.stream().filter(one -> one.message().equals(type)).findFirst().orElse(null);
        if (step == null)
            throw error("ILLEGAL_MESSAGE_STATE", "state " + state.name + " of " + state.protocol.name() + " does not allow " + type
                    + (possible.isEmpty() ? "; it is terminal" : "; it allows "
                    + String.join(", ", possible.stream().map(ActorProtocolTypestateV1.Transition::message).toList())));
        stays(expr(message));
        use(binding);
        return new Value(Kind.STEP, new State(state.actor, state.protocol, step.to()), binding.name, step(state, step), null);
    }

    /** Any other syntax: its expressions run in order, and each of its blocks may or may not run. */
    private void unknown(Object node) {
        if (!(node instanceof Ast.LiteralExpr)) for (Object child : children(node)) visit(child);
    }

    private void visit(Object child) {
        switch (child) {
            case List<?> many when !many.isEmpty() && many.getFirst() instanceof Ast.Stmt -> {
                @SuppressWarnings("unchecked")
                List<Ast.Stmt> body = (List<Ast.Stmt>) many;
                maybe(() -> block(body));
            }
            case List<?> many -> many.forEach(this::visit);
            case Ast.Expr expression -> stays(expr(expression));
            case Ast.Stmt statement -> statement(statement);
            case Ast.Pattern ignored -> { }
            case Ast.TypeRef type -> refuseKept(type);
            case null -> { }
            default -> {
                if (child instanceof Ast.FunctionDecl || child instanceof Ast.MethodDecl || child instanceof Ast.ConstructorDecl) scan(child);
                else if (isNode(child)) for (Object inner : children(child)) visit(inner);
            }
        }
    }
}
