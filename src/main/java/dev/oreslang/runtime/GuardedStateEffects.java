package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Fail-closed nonparking source effect profile for an already ordinarily
 * type/ownership-checked guarded call. Resolves ordinary nested method bodies
 * and a small set of typed in-memory primitives. Unknown dispatch, host
 * effects, task control, and recursion are never admitted.
 */
public final class GuardedStateEffects {
    private static final Ast.TypeRef INT = Ast.TypeRef.simple("int");
    private static final Ast.TypeRef BOOL = Ast.TypeRef.simple("bool");
    private static final Ast.TypeRef STRING = Ast.TypeRef.simple("String");
    private static final Ast.TypeRef VOID = Ast.TypeRef.simple("void");
    private static final Ast.TypeRef UNKNOWN = Ast.TypeRef.inferred();

    private final Function<String, Ast.ClassDecl> classes;
    private final Set<Object> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private int remaining = 20000;
    private String nominalPrefix = "";
    /** Resolves {@code name} or {@code module.name} by arity; null outside a block. */
    private BiFunction<String, Integer, Ast.FunctionDecl> functions;
    private final Set<Ast.FunctionDecl> verified = Collections.newSetFromMap(new IdentityHashMap<>());
    private List<Ast.TypeRef> blockResults;

    private GuardedStateEffects(Function<String, Ast.ClassDecl> classes) {
        this.classes = classes;
    }

    /**
     * Verify a guarded block and return its result type: void, a scalar or an
     * Array of scalars. {@code captures} types the outer names it may read.
     */
    public static Ast.TypeRef verifyBlock(GuardedStateBlocks.Site site, Function<String, Ast.TypeRef> captures,
                                          Function<String, Ast.ClassDecl> classes,
                                          BiFunction<String, Integer, Ast.FunctionDecl> functions) {
        GuardedStateEffects effects = new GuardedStateEffects(classes);
        effects.functions = functions;
        effects.blockResults = new java.util.ArrayList<>();
        effects.captures = captures;
        Map<String, Ast.TypeRef> env = new HashMap<>();
        site.slots().forEach((name, field) -> env.put(name, SealedOwnedState.scalar(field.type())
                ? field.type() : Ast.TypeRef.borrowed(field.type(), site.write())));
        effects.statements(site.body(), env, null, site.write());
        if (effects.blockResults.isEmpty()) return VOID;
        Ast.TypeRef result = effects.blockResults.getFirst();
        if (!SealedOwnedState.scalar(result) && !GuardedStateBlocks.arraySlot(result)
                || effects.blockResults.stream().anyMatch(next -> !next.equals(result)))
            throw denied("block requires one independent scalar or Array result");
        return result;
    }

    private Function<String, Ast.TypeRef> captures;
    /** Import name, with its dot, of the module whose function is being verified. */
    private String modulePrefix = "";

    private Ast.TypeRef sourceFunction(String prefix, String name, Ast.CallExpr call,
                                       Map<String, Ast.TypeRef> env, Ast.ClassDecl self, boolean write) {
        Ast.FunctionDecl target = functions.apply(prefix + name, call.arguments().size());
        if (target == null) throw denied("unresolved source function " + prefix + name);
        for (Ast.Expr argument : call.arguments()) expression(argument, env, self, write);
        if (!verified.contains(target)) {
            String previousModule = modulePrefix;
            String previousNominal = nominalPrefix;
            modulePrefix = prefix;
            nominalPrefix = prefix;
            try {
                function(target);
            } finally {
                modulePrefix = previousModule;
                nominalPrefix = previousNominal;
            }
            verified.add(target);
        }
        return target.returnType();
    }

    /** A local, or a scalar the block itself reads from its enclosing method. */
    private Ast.TypeRef named(String name, Map<String, Ast.TypeRef> env) {
        Ast.TypeRef type = env.get(name);
        if (type != null || captures == null || !visiting.isEmpty()) return type;
        Ast.TypeRef outer = captures.apply(name);
        return outer != null && SealedOwnedState.scalar(outer) ? outer : null;
    }

    public static void verifyMethod(Ast.ClassDecl owner, Ast.MethodDecl method,
                                    Function<String, Ast.ClassDecl> classes) {
        new GuardedStateEffects(classes).method(owner, method, owner.name());
    }

    public static void verifyFunction(Ast.FunctionDecl function, Function<String, Ast.ClassDecl> classes) {
        new GuardedStateEffects(classes).function(function);
    }

    /** As above, for a function that may itself call other source functions. */
    public static void verifyFunction(Ast.FunctionDecl function, Function<String, Ast.ClassDecl> classes,
                                      BiFunction<String, Integer, Ast.FunctionDecl> functions) {
        GuardedStateEffects effects = new GuardedStateEffects(classes);
        effects.functions = functions;
        effects.function(function);
    }

    private static IllegalArgumentException denied(String detail) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: guarded call " + detail);
    }

    private void tick() { if (--remaining < 0) throw denied("effect proof budget"); }

    private void enter(Object callable) {
        if (visiting.size() >= 32 || !visiting.add(callable)) throw denied("recursive or deep call graph");
    }

    private static boolean writable(Ast.MethodDecl method) {
        return method.explicitReceiverType() != null && method.explicitReceiverType().isBorrow()
                && method.explicitReceiverType().mutableBorrow();
    }

    private void method(Ast.ClassDecl owner, Ast.MethodDecl method, String concreteReceiver) {
        if (GuardedStateCalls.method(owner, method.name(), method.arity()) != method
                || method.isAbstract() || method.async() || method.suspends() || method.structural()
                || method.critical() || !method.genericParameters().isEmpty())
            throw denied("method has unverified or parking effects: " + method.name());
        enter(method);
        String previousPrefix = nominalPrefix;
        int separator = concreteReceiver.lastIndexOf('.');
        if (separator >= 0) nominalPrefix = concreteReceiver.substring(0, separator + 1);
        try {
            Map<String, Ast.TypeRef> env = parameters(method.parameters());
            // A class name may be qualified by a linked import. Its exact
            // declaration is also passed for self-field resolution below.
            env.put("self", Ast.TypeRef.simple(owner.name()));
            statements(method.body(), env, owner, writable(method));
        } finally {
            nominalPrefix = previousPrefix;
            visiting.remove(method);
        }
    }

    private void function(Ast.FunctionDecl function) {
        if (function == null || function.actorKind() != Ast.ActorKind.NONE
                || function.kind() != Ast.CallableKind.FNC || function.async() || function.suspends()
                || function.generator() || function.structural() || function.nonLexical()
                || function.trapped() || !function.genericParameters().isEmpty() || function.name().equals("init"))
            throw denied("function has unverified or parking effects");
        enter(function);
        try { statements(function.body(), parameters(function.parameters()), null, false); }
        finally { visiting.remove(function); }
    }

    private static Map<String, Ast.TypeRef> parameters(List<Ast.Param> params) {
        Map<String, Ast.TypeRef> map = new HashMap<>();
        for (Ast.Param param : params) {
            Ast.TypeRef type = param.type();
            if (!type.isBorrow() && !SealedOwnedState.scalar(type) && !param.consuming())
                type = Ast.TypeRef.borrowed(type, param.mutable());
            map.put(param.name(), type);
        }
        return map;
    }

    private void statements(List<Ast.Stmt> body, Map<String, Ast.TypeRef> env,
                            Ast.ClassDecl self, boolean write) {
        for (Ast.Stmt stmt : body) statement(stmt, env, self, write);
    }

    private void statement(Ast.Stmt stmt, Map<String, Ast.TypeRef> env,
                           Ast.ClassDecl self, boolean write) {
        tick();
        if (stmt instanceof Ast.BindingStmt binding && binding.initializer() != null) {
            Ast.TypeRef type = expression(binding.initializer(), env, self, write);
            Ast.TypeRef declared = binding.declaredType() == null ? type : binding.declaredType();
            if (!SealedOwnedState.scalar(declared) && !declared.isBorrow()
                    && !(binding.initializer() instanceof Ast.NewExpr)
                    && !(binding.initializer() instanceof Ast.RuntimeCallExpr op && op.operation().equals("take")))
                declared = Ast.TypeRef.borrowed(declared, false);
            env.put(binding.name(), declared);
        } else if (stmt instanceof Ast.ReturnStmt returned) {
            Ast.TypeRef type = returned.value() == null ? VOID : expression(returned.value(), env, self, write);
            if (blockResults != null && visiting.isEmpty()) blockResults.add(type);
        } else if (stmt instanceof Ast.ExprStmt expr) {
            expression(expr.expression(), env, self, write);
        } else if (stmt instanceof Ast.BlockStmt block) {
            statements(block.body(), new HashMap<>(env), self, write);
        } else if (stmt instanceof Ast.IfStmt conditional) {
            for (var branch : conditional.branches()) {
                expression(branch.condition(), env, self, write);
                statements(branch.body(), new HashMap<>(env), self, write);
            }
            statements(conditional.elseBody(), new HashMap<>(env), self, write);
        } else if (stmt instanceof Ast.LoopStmt loop) {
            statements(loop.body(), new HashMap<>(env), self, write);
        } else if (stmt instanceof Ast.ForStmt loop) {
            var inner = new HashMap<>(env);
            if (loop.initializer() != null) statement(loop.initializer(), inner, self, write);
            if (loop.condition() != null) expression(loop.condition(), inner, self, write);
            if (loop.update() != null) expression(loop.update(), inner, self, write);
            statements(loop.body(), new HashMap<>(inner), self, write);
        } else if (stmt instanceof Ast.ForOfStmt loop && !loop.asyncIteration()) {
            Ast.TypeRef sequence = concrete(expression(loop.iterable(), env, self, write));
            if (!array(sequence)) throw denied("only typed in-memory Array iteration is admitted");
            var inner = new HashMap<>(env);
            Ast.TypeRef element = sequence.arguments().getFirst();
            inner.put(loop.bindingName(), SealedOwnedState.scalar(element)
                    ? element : Ast.TypeRef.borrowed(element, false));
            statements(loop.body(), inner, self, write);
        } else if (!(stmt instanceof Ast.BreakStmt) && !(stmt instanceof Ast.ContinueStmt)) {
            throw denied("unsupported statement " + stmt.getClass().getSimpleName());
        }
    }

    private static Ast.TypeRef concrete(Ast.TypeRef type) {
        return type.isBorrow() ? type.borrowedTarget() : type;
    }

    /** Nested source methods resolve sibling nominals in their own imported
     * module, rather than inheriting the initiating function's qualifier. */
    private Ast.ClassDecl classFor(String name) {
        if (!nominalPrefix.isEmpty() && name.indexOf('.') < 0) {
            Ast.ClassDecl qualified = classes.apply(nominalPrefix + name);
            if (qualified != null) return qualified;
        }
        return classes.apply(name);
    }

    private boolean array(Ast.TypeRef type) {
        return type.name().equals("Array") && type.arguments().size() == 1
                && !type.inferArguments() && classFor("Array") == null;
    }

    private static boolean writablePlace(Ast.Expr value, Map<String, Ast.TypeRef> env, boolean write) {
        while (value instanceof Ast.MemberExpr member) value = member.receiver();
        if (!(value instanceof Ast.NameExpr name)) return false;
        if (name.name().equals("self")) return write;
        Ast.TypeRef type = env.get(name.name());
        return type != null && (!type.isBorrow() || type.mutableBorrow());
    }

    private Ast.ClassDecl receiverClass(Ast.Expr expr, Ast.TypeRef type, Ast.ClassDecl self) {
        return expr instanceof Ast.NameExpr name && name.name().equals("self") ? self
                : classFor(concrete(type).name());
    }

    private Ast.TypeRef expression(Ast.Expr expr, Map<String, Ast.TypeRef> env,
                                   Ast.ClassDecl self, boolean write) {
        tick();
        if (expr instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof Long) return INT;
            if (literal.value() instanceof Boolean) return BOOL;
            if (literal.value() instanceof String) return STRING;
            throw denied("unsupported literal");
        }
        if (expr instanceof Ast.NameExpr name) {
            Ast.TypeRef known = named(name.name(), env);
            if (known != null) return known;
            if (name.name().equals("None")) return UNKNOWN;
            throw denied("ambient value " + name.name());
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            Ast.TypeRef left = expression(binary.left(), env, self, write);
            expression(binary.right(), env, self, write);
            return switch (binary.operator()) {
                case "eq", "neq", "==", "!=", "<", "<=", ">", ">=", "&&", "||" -> BOOL;
                case "+", "-", "*", "/", "%" -> left;
                default -> throw denied("unverified operator");
            };
        }
        if (expr instanceof Ast.UnaryExpr loan && Set.of("&", "&mut").contains(loan.operator())) {
            if (loan.operator().equals("&mut") && !writablePlace(loan.operand(), env, write))
                throw denied("read-only guard cannot lend a slot for writing");
            return Ast.TypeRef.borrowed(concrete(expression(loan.operand(), env, self, write)),
                    loan.operator().equals("&mut"));
        }
        if (expr instanceof Ast.UnaryExpr unary && Set.of("-", "+", "!").contains(unary.operator())) {
            return expression(unary.operand(), env, self, write);
        }
        // Throwing a plain Error cannot wait; it ends the guard.
        if (expr instanceof Ast.RuntimeCallExpr thrown && thrown.operation().equals("throw")
                && thrown.arguments().size() == 1 && thrown.arguments().getFirst() instanceof Ast.NewExpr error
                && error.type().name().equals("Error") && error.type().arguments().isEmpty()
                && error.arguments().size() == 1) {
            if (!expression(error.arguments().getFirst(), env, self, write).equals(STRING))
                throw denied("Error message must be a String");
            // The prelude's Error has a plain generated constructor, which
            // the allocation rule accepts; a class with a custom one is not.
            if (classFor("Error") != null) expression(error, env, self, write);
            return UNKNOWN;
        }
        if (expr instanceof Ast.RuntimeCallExpr ownership && ownership.arguments().size() == 1
                && Set.of("take", "borrow", "copy!!", "$binding_transfer").contains(ownership.operation())) {
            return expression(ownership.arguments().getFirst(), env, self, write);
        }
        if (expr instanceof Ast.MemberExpr member) {
            Ast.TypeRef receiver = concrete(expression(member.receiver(), env, self, write));
            if (array(receiver) && member.member().equals("size")
                    || SealedOwnedState.scalar(receiver) && member.member().equals("length")) return INT;
            Ast.ClassDecl owner = receiverClass(member.receiver(), receiver, self);
            if (owner != null && owner.actorKind() == Ast.ActorKind.NONE && owner.parents().isEmpty())
                for (var field : owner.fields()) if (field.name().equals(member.member())) return field.type();
            throw denied("unresolved data projection: " + member.member());
        }
        if (expr instanceof Ast.AssignExpr assign) {
            if (assign.target() instanceof Ast.MemberExpr && !writablePlace(assign.target(), env, write))
                throw denied("read-only call cannot mutate loaned field");
            if (!(assign.target() instanceof Ast.NameExpr || assign.target() instanceof Ast.MemberExpr))
                throw denied("unverified assignment target");
            if (assign.target() instanceof Ast.NameExpr local && !env.containsKey(local.name()))
                throw denied("cannot assign a captured value");
            expression(assign.target(), env, self, write);
            return expression(assign.value(), env, self, write);
        }
        if (expr instanceof Ast.NewExpr created) {
            if (array(created.type()) && created.arguments().isEmpty()) return created.type();
            Ast.ClassDecl klass = classFor(created.type().name());
            if (klass == null || klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract()
                    || !klass.parents().isEmpty() || !klass.genericParameters().isEmpty()
                    || klass.constructor() != null || !created.type().arguments().isEmpty())
                throw denied("allocation requires a plain generated constructor: " + created.type().name());
            for (Ast.FieldDecl field : klass.fields()) {
                Ast.Expr init = field.initializer();
                if (init != null && !(init instanceof Ast.LiteralExpr)
                        && !(init instanceof Ast.NewExpr empty && array(empty.type()) && empty.arguments().isEmpty()))
                    throw denied("allocation has unproved field initializer");
            }
            for (Ast.Expr arg : created.arguments()) expression(arg, env, self, write);
            return created.type();
        }
        if (expr instanceof Ast.CallExpr call && call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()) {
            if (call.callee() instanceof Ast.NameExpr name && !env.containsKey(name.name())
                    && Set.of("Some", "Ok", "Err").contains(name.name())) {
                for (Ast.Expr argument : call.arguments()) expression(argument, env, self, write);
                return UNKNOWN;
            }
            if (functions != null && call.callee() instanceof Ast.NameExpr name
                    && named(name.name(), env) == null) {
                return sourceFunction(modulePrefix, name.name(), call, env, self, write);
            }
            if (functions != null && visiting.isEmpty() && call.callee() instanceof Ast.MemberExpr qualified
                    && qualified.receiver() instanceof Ast.NameExpr module && named(module.name(), env) == null) {
                return sourceFunction(module.name() + ".", qualified.member(), call, env, self, write);
            }
            if (call.callee() instanceof Ast.MemberExpr member) {
                Ast.TypeRef receiver = concrete(expression(member.receiver(), env, self, write));
                for (Ast.Expr argument : call.arguments()) expression(argument, env, self, write);
                if (array(receiver)) {
                    if (!writablePlace(member.receiver(), env, write) && Set.of("add", "set").contains(member.member()))
                        throw denied("read-only call cannot mutate state Array");
                    return switch (member.member()) {
                        case "get", "get_copy" -> receiver.arguments().getFirst();
                        case "add", "set" -> VOID;
                        default -> throw denied("unverified Array operation " + member.member());
                    };
                }
                Ast.ClassDecl owner = receiverClass(member.receiver(), receiver, self);
                Ast.MethodDecl method = GuardedStateCalls.method(owner, member.member(), call.arguments().size());
                if (!writablePlace(member.receiver(), env, write) && writable(method))
                    throw denied("read-only call cannot use mutable state method");
                method(owner, method, receiver.name());
                return method.returnType();
            }
        }
        throw denied("unknown or parking expression " + (expr instanceof Ast.RuntimeCallExpr operation
                ? operation.operation() : expr.getClass().getSimpleName()));
    }
}
