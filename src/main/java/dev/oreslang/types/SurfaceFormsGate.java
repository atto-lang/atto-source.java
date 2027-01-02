package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

import java.util.List;

/**
 * Rejects surface forms that the parser accepts from the atto-spec rulings of
 * 2026-12-31 (decisions/2026-12-31-grammar-corpus-gaps.md and
 * decisions/2026-12-31-open-surface-forms.md) but that this backend does not
 * yet check or lower. Parsing decides the syntax; this gate keeps every such
 * form from being silently accepted, so each fails with
 * {@code E_SURFACE_NOT_LOWERED} and names the form.
 */
public final class SurfaceFormsGate {
    private SurfaceFormsGate() {}

    /** The one code every unlowered surface form fails with. */
    public static final String CODE = "E_SURFACE_NOT_LOWERED";

    public static IllegalArgumentException notLowered(String form) {
        return new IllegalArgumentException(CODE + ": " + form
                + " is parsed but has no checked lowering on the Java backend");
    }

    /** Declarations, inner attributes and bundle types that carry no lowering yet. */
    static void checkDeclarations(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Annotation annotation : module.annotations())
                if (annotation.name().startsWith(Parser.INNER_ATTRIBUTE_PREFIX)) checkInnerAttribute(annotation);
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.StateContainerDecl container && !container.identityFields().isEmpty())
                    throw notLowered("state container identity fields outside state { } in " + container.name());
                if (declaration instanceof Ast.ClassDecl actor && actor.annotations().stream()
                        .anyMatch(a -> a.name().equals(Parser.UNARY_ACTOR_MARKER))) checkUnaryActor(actor);
                if (declaration instanceof Ast.CapabilityDecl capability)
                    throw notLowered("capability " + capability.name());
                if (declaration instanceof Ast.TypeAliasDecl alias && mentionsBundle(alias.target()))
                    throw notLowered("parametric bundle type " + alias.name());
            }
        }
    }

    /**
     * {@code #![deny(unsafe)]} and {@code #![forbid(unsafe)]} hold on this
     * backend, which rejects every use of {@code unsafe}. No other inner
     * attribute is enforced yet, so none is accepted.
     */
    private static void checkInnerAttribute(Ast.Annotation attribute) {
        String name = attribute.name().substring(Parser.INNER_ATTRIBUTE_PREFIX.length());
        List<Ast.TypeRef> arguments = attribute.arguments();
        boolean unsafeLint = (name.equals("deny") || name.equals("forbid")) && !arguments.isEmpty()
                && arguments.stream().allMatch(a -> a.name().equals("unsafe") && a.arguments().isEmpty());
        if (!unsafeLint) throw notLowered("inner attribute #![" + name + "(...)]");
    }

    /**
     * OSF-09: a unary actor answers through the request: its {@code receive}
     * returns {@code void} and replies with {@code mail.respond_with(...)}.
     * A receive that returns the answer is invalid. A valid one still has no
     * checked one-reply lowering here.
     */
    private static void checkUnaryActor(Ast.ClassDecl actor) {
        for (Ast.MethodDecl method : actor.methods()) {
            if (!method.name().equals("receive")) continue;
            Ast.TypeRef result = method.returnType();
            if (result != null && !result.name().equals("void"))
                throw new IllegalArgumentException("E_UNARY_RECEIVE_RETURNS: unary actor " + actor.name()
                        + " answers with mail.respond_with(...); its receive returns void, not "
                        + result.name());
        }
        throw notLowered("unary actor " + actor.name());
    }

    /** Whether a type mentions a bundle, a bundle derivation or an inference binder. */
    public static boolean mentionsBundle(Ast.TypeRef type) {
        if (type == null) return false;
        if (type.name().equals(Ast.TypeRef.BUNDLE) || type.name().equals(Ast.TypeRef.BUNDLE_WITH)
                || type.name().equals(Ast.TypeRef.INFER_BINDER)) return true;
        for (Ast.TypeRef argument : type.arguments()) if (mentionsBundle(argument)) return true;
        return false;
    }
}
