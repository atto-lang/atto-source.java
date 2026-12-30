package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.List;

/** Positional source actor startup's bounded, Copy-only v1 profile. */
public final class ActorStartupProfile {
    private ActorStartupProfile() { }

    public static boolean copyShape(Ast.TypeRef type) {
        return SealedOwnedState.scalar(type) || !type.inferArguments()
                && type.name().equals("ActorRef") && type.arguments().size() == 1
                && !type.arguments().getFirst().inferArguments()
                && type.arguments().getFirst().arguments().isEmpty()
                && !type.arguments().getFirst().isBorrow();
    }

    public static Ast.MethodDecl init(Ast.ClassDecl actor) {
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
                    || !copyShape(parameter.type()))
                throw denied("init parameters require verified immutable scalar or ActorRef transfer");
        }
        return hook;
    }

    public static List<Ast.Param> requireArity(Ast.ClassDecl actor, int count) {
        Ast.MethodDecl hook = init(actor);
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
