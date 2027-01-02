package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.List;

/** Positional source actor startup's bounded, Copy-only v1 profile. */
public final class ActorStartupProfile {
    private ActorStartupProfile() { }

    static boolean requireExplicitSupervisor(String setting) {
        if (setting == null || "0".equals(setting)) return false;
        if ("1".equals(setting)) return true;
        throw new IllegalArgumentException("E_SPAWN_POLICY: invalid ATTO_REQUIRE_EXPLICIT_SUPERVISOR");
    }

    static int workerLimit(String setting, int ceiling) {
        if (setting == null) return ceiling;
        int limit;
        try { limit = Integer.parseInt(setting); }
        catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("E_SPAWN_POLICY: invalid ATTO_WORKERS_MAX_CHILDREN", invalid);
        }
        if (limit < 1 || limit > ceiling || !Integer.toString(limit).equals(setting))
            throw new IllegalArgumentException("E_SPAWN_POLICY: invalid ATTO_WORKERS_MAX_CHILDREN");
        return limit;
    }

    /** {@code init} holds the named startup fields, or null when the spawn gives none. */
    public record Selection(Ast.NewExpr target, Ast.ObjectExpr init, boolean workers, Integer mailboxCapacity) {
        /** Every value the spawn evaluates, in source order: positional arguments, then named fields. */
        public List<Ast.Expr> operands() {
            var operands = new java.util.ArrayList<Ast.Expr>(target.arguments());
            if (init != null) for (Ast.ObjectField field : init.fields()) operands.add(field.value());
            return List.copyOf(operands);
        }
    }

    /** Validate the complete internal operand vector in every consumer, even
     * for a synthesized or deserialized tree that bypassed source parsing. */
    public static Selection selection(Ast.RuntimeCallExpr call) {
        var args = call.arguments();
        if (!call.operation().equals("spawn") || args.isEmpty()
                || !(args.getFirst() instanceof Ast.NewExpr target))
            throw denied("internal spawn requires a single nominal target");
        Ast.ObjectExpr init = null;
        if (args.size() > 1 && args.get(1) instanceof Ast.ObjectExpr named) {
            if (!named.structuralRecord() || named.fields().stream().anyMatch(Ast.ObjectField::spread)
                    || !target.arguments().isEmpty())
                throw new IllegalArgumentException("E_INIT_SCHEMA: invalid startup payload");
            init = named;
            args = new java.util.ArrayList<>(args);
            args.remove(1);
        }
        if (args.size() > 3) throw denied("internal spawn requires a single nominal target");
        boolean strict = requireExplicitSupervisor(System.getenv("ATTO_REQUIRE_EXPLICIT_SUPERVISOR"));
        if (args.size() == 1) {
            if (strict)
                throw new IllegalArgumentException("E_SUPERVISOR_REQUIRED: select a supervisor at spawn");
            return new Selection(target, init, false, null);
        }
        if (!(args.get(1) instanceof Ast.LiteralExpr owner) || !"workers".equals(owner.value()))
            throw denied("unknown supervisor authority");
        if (args.size() == 2) return new Selection(target, init, true, null);
        if (!(args.get(2) instanceof Ast.LiteralExpr literal) || !(literal.value() instanceof Long limit)
                || limit < 1 || limit > Integer.MAX_VALUE) throw denied("invalid mailbox capacity");
        return new Selection(target, init, true, limit.intValue());
    }

    public static boolean copyShape(Ast.TypeRef type) {
        return SealedOwnedState.scalar(type) || !type.inferArguments()
                && type.name().equals("ActorRef") && type.arguments().size() == 1
                && !type.arguments().getFirst().inferArguments()
                && type.arguments().getFirst().arguments().isEmpty()
                && !type.arguments().getFirst().isBorrow();
    }

    /** @param plainEnum whether a name is an enum of plain data, which the source file's own declarations decide */
    public static Ast.MethodDecl init(Ast.ClassDecl actor, java.util.function.Predicate<String> plainEnum) {
        if (actor.actorKind() == Ast.ActorKind.NONE) return null;
        List<Ast.MethodDecl> hooks = actor.methods().stream().filter(m -> m.name().equals("init")).toList();
        if (hooks.isEmpty()) return null;
        if (hooks.size() != 1 || actor.methods().stream().anyMatch(m -> m.name().equals("on_start")))
            throw denied("actor must have exactly one init hook, without on_start or overloads");
        Ast.MethodDecl hook = hooks.getFirst();
        if (actor.isAbstract() || actor.actorKind() == Ast.ActorKind.UNTRUSTED
                || actor.actorConcurrency().transport() != Ast.ActorTransport.GENERIC
                || !actor.parents().isEmpty() || !actor.genericParameters().isEmpty()
                || hook.isStatic() || hook.isAbstract() || hook.async() || hook.suspends()
                || hook.structural() || hook.critical() || hook.explicitReceiverType() != null
                || hook.visibility() == Ast.Visibility.PUBLIC || !hook.genericParameters().isEmpty()
                || hook.parameters().size() > 64) {
            throw denied("init requires one private synchronous concrete trusted generic-transport actor hook");
        }
        for (Ast.Param parameter : hook.parameters()) {
            if (parameter.consuming() || parameter.mutable() || parameter.structural()
                    || !copyShape(parameter.type()) && !(!parameter.type().inferArguments()
                            && !parameter.type().isBorrow() && parameter.type().arguments().isEmpty()
                            && plainEnum.test(parameter.type().name())))
                throw denied("init parameters require an immutable scalar, an ActorRef or an enum of plain data");
        }
        return hook;
    }

    public static List<Ast.Param> requireArity(Ast.ClassDecl actor, int count,
                                               java.util.function.Predicate<String> plainEnum) {
        Ast.MethodDecl hook = init(actor, plainEnum);
        List<Ast.Param> parameters = hook == null ? List.of() : hook.parameters();
        if (hook == null && count != 0)
            throw denied("actor '" + actor.name() + "' does not accept constructor/startup arguments");
        if (parameters.size() != count)
            throw denied("actor '" + actor.name() + "' accepts " + parameters.size()
                    + " positional startup arguments, got " + count);
        return parameters;
    }

    private static IllegalArgumentException denied(String detail) {
        return new IllegalArgumentException("E_ACTOR_INIT_TRANSFER_UNSUPPORTED: " + detail);
    }
}
