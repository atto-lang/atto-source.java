package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.List;

/** Named arguments of a call whose parameter names are known. Immutable compiler plans carry whole
 * source items; argument expressions are evaluated in lexical order before
 * ABI placement. No dynamic label lookup or spread. DefaultArgumentsV1
 * has already written out every argument that the source leaves out. Labels never select an overload. */
public final class DirectNamedCallV1 {
    private DirectNamedCallV1() {}
    public static boolean hasNamed(Ast.CallExpr call) {
        // The evaluator also checks positional calls. CallExpr snapshots its
        // argument list, so this scan needs neither a stream nor an iterator.
        return hasNamed(call.arguments());
    }
    public static boolean hasNamed(List<Ast.Expr> args) {
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i) instanceof Ast.NamedArgExpr) return true;
        }
        return false;
    }
    public static IllegalArgumentException unsupported() {
        return new IllegalArgumentException("NAMED_CALL_BINDING_UNSUPPORTED: named arguments need a function, method or constructor whose parameter names are known here");
    }
    private static boolean copyType(Ast.TypeRef type, int depth) {
        if (depth > 32 || type == null || type.inferArguments() || type.isBorrow()) return false;
        if (type.isTupleType()) return type.arguments().size() <= 64
                && type.arguments().stream().allMatch(t -> copyType(t, depth + 1));
        return type.arguments().isEmpty() && (type.name().equals("int") || type.name().equals("i32") || type.name().equals("bool"));
    }
    public static boolean supportsLexicalPunType(Ast.TypeRef type) {
        return copyType(type, 0);
    }
    /** A call that the closed direct plan covers; every other named call uses its ordinary check. */
    static boolean direct(Ast.CallExpr call, Ast.FunctionDecl target) {
        return !(call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent() || !hasNamed(call)
                || !(call.callee() instanceof Ast.NameExpr name) || !name.name().equals(target.name())
                || target.actorKind() != Ast.ActorKind.NONE || target.async() || target.suspends()
                || target.generator() || target.trapped() || target.structural() || target.nonLexical()
                || !target.genericParameters().isEmpty() || target.parameters().size() > 64
                || target.returnType() == null || target.returnType().isBorrow()
                || target.parameters().stream().anyMatch(Ast.Param::structural));
    }
    public static CheckedCallPlan bind(Ast.CallExpr call, Ast.FunctionDecl target) {
        return bind(call, target, named -> false);
    }
    static CheckedCallPlan bind(Ast.CallExpr call, Ast.FunctionDecl target,
            java.util.function.Predicate<Ast.NamedArgExpr> provedNonPair) {
        if (!direct(call, target)) throw unsupported();
        return bind(names(target.parameters()), call.arguments(), provedNonPair);
    }
    /** Matches each argument to one parameter name. Every parameter must be supplied. */
    static CheckedCallPlan bind(List<String> parameters, List<Ast.Expr> arguments,
            java.util.function.Predicate<Ast.NamedArgExpr> provedNonPair) {
        var inputs = new ArrayList<CheckedCallPlan.InputSlot>();
        for (int i = 0; i < arguments.size(); i++) {
            Ast.Expr item = arguments.get(i);
            if (item instanceof Ast.SpreadExpr) throw unsupported();
            if (item instanceof Ast.NamedArgExpr named) {
                if (named.value() instanceof Ast.SpreadExpr) throw unsupported();
                if (named.pun() && !provedNonPair.test(named)) {
                    throw new IllegalArgumentException("NAMED_PUN_TYPE_UNSUPPORTED: checked non-Pair source type required; Pair payload/key lowering is not enabled");
                }
                inputs.add(CheckedCallPlan.InputSlot.named(named.name(), i));
            } else inputs.add(CheckedCallPlan.InputSlot.positional(i));
        }
        return CheckedCallPlan.required(parameters, inputs);
    }
    /**
     * Replay shape only for the exact source pun objects already admitted by
     * a checker-issued, program-local dispatch plan. This does not prove types
     * or authorize execution and never replaces the checker entry point.
     */
    public static CheckedCallPlan replayCheckedShape(Ast.CallExpr call, List<Ast.Param> parameters,
            List<Ast.NamedArgExpr> checkedPuns) {
        List<Ast.NamedArgExpr> sourcePuns = call.arguments().stream()
                .filter(a -> a instanceof Ast.NamedArgExpr n && n.pun())
                .map(a -> (Ast.NamedArgExpr) a).toList();
        if (sourcePuns.size() != checkedPuns.size())
            throw new IllegalArgumentException("checked pun provenance count mismatch");
        for (int i = 0; i < sourcePuns.size(); i++) {
            if (sourcePuns.get(i) != checkedPuns.get(i))
                throw new IllegalArgumentException("checked pun provenance identity mismatch");
        }
        // Revalidate the shape of the checker-issued target. Argument types
        // were proved against the declaration environment.
        return bind(names(parameters), call.arguments(), n -> checkedPuns.stream().anyMatch(p -> p == n));
    }

    public static List<Ast.Expr> sourceArguments(Ast.CallExpr call) {
        return sourceArguments(call.arguments());
    }
    public static List<Ast.Expr> sourceArguments(List<Ast.Expr> arguments) {
        return arguments.stream().map(DirectNamedCallV1::value).toList();
    }
    static Ast.Expr value(Ast.Expr argument) {
        return argument instanceof Ast.NamedArgExpr named ? named.value() : argument;
    }
    public static List<Ast.Param> sourceParameters(Ast.FunctionDecl target, CheckedCallPlan plan) {
        return sourceParameters(target.parameters(), plan);
    }
    static List<Ast.Param> sourceParameters(List<Ast.Param> parameters, CheckedCallPlan plan) {
        return plan.sourceOrder().stream().map(slot -> parameters.get(slot.parameterIndex())).toList();
    }
    static List<String> names(List<Ast.Param> parameters) {
        return parameters.stream().map(Ast.Param::name).toList();
    }
    /** The binding of a call the type checker has accepted, for passes that know its parameters. */
    public static CheckedCallPlan accepted(List<String> parameters, List<Ast.Expr> arguments) {
        return bind(parameters, arguments, pun -> true);
    }
    /** Argument {@code i} of the result fills parameter {@code i}; null when a label does not fit. */
    public static List<Ast.Expr> parameterOrder(List<Ast.Param> parameters, List<Ast.Expr> arguments) {
        if (!hasNamed(arguments)) return arguments;
        try {
            return abiValues(accepted(names(parameters), arguments), sourceArguments(arguments));
        } catch (IllegalArgumentException doesNotFit) {
            return null;
        }
    }
    public static <T> List<T> abiValues(CheckedCallPlan plan, List<T> sourceValues) {
        if (sourceValues.size() != plan.suppliedCount() || plan.omittedCount() != 0) {
            throw new IllegalStateException("direct named call value count disagrees with checked plan");
        }
        return plan.abiToSource().stream().map(sourceValues::get).toList();
    }
}
