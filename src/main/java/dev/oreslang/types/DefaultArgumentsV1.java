package dev.oreslang.types;

import dev.oreslang.ast.Ast;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Writes out the arguments that a call leaves out (atto-spec, chapter 27).
 *
 * <p>{@code f(1)} for {@code fnc f(int a, int b? = 10)} becomes {@code f(1, 10)}. The type
 * checker replaces the call and checks the result, so ownership, effects and every backend
 * only ever see a complete call. Defaults are constants and come after the written
 * arguments, in parameter order.
 */
final class DefaultArgumentsV1 {
    private DefaultArgumentsV1() { }

    /** Whether {@code argument} is {@code _} or {@code omit}: a written place with no value. */
    static boolean isHole(Ast.Expr argument, java.util.function.Predicate<String> isBound) {
        return argument instanceof Ast.NameExpr name
                && (name.name().equals("_") || name.name().equals("omit")) && !isBound.test(name.name());
    }

    static boolean hasHole(List<Ast.Expr> arguments, java.util.function.Predicate<String> isBound) {
        for (Ast.Expr argument : arguments) {
            if (isHole(DirectNamedCallV1.value(argument), isBound)) return true;
        }
        return false;
    }

    /**
     * The complete argument list, or null when this call needs no change or no candidate
     * has defaults.
     *
     * @param arity      how many arguments the call writes, with each spread counted in full
     * @param candidates the parameter lists that the callee's name can mean, one per arity
     */
    static List<Ast.Expr> complete(List<Ast.Expr> arguments, int arity, Collection<List<Ast.Param>> candidates,
                                   java.util.function.Predicate<String> isBound, String label) {
        boolean holes = hasHole(arguments, isBound);
        if (!holes && candidates.stream().anyMatch(params -> params.size() == arity)) return null;
        if (candidates.stream().allMatch(params -> params.stream().noneMatch(p -> p.defaultValue() != null))) {
            return null;
        }
        List<Ast.Expr> found = null;
        IllegalArgumentException refused = null;
        for (List<Ast.Param> params : candidates) {
            if (params.size() < arity) continue;
            try {
                List<Ast.Expr> completed = bind(arguments, arity, params, isBound, label);
                if (found != null) {
                    throw new AmbiguousCall("E_AMBIGUOUS_OVERLOAD: " + label
                            + " has more than one declaration that fits when arguments are left out");
                }
                found = completed;
            } catch (AmbiguousCall ambiguous) {
                throw ambiguous;
            } catch (IllegalArgumentException doesNotFit) {
                refused = doesNotFit;
            }
        }
        // With one declaration, its own reason is the useful one.
        if (found == null && refused != null && candidates.size() == 1) throw refused;
        return found;
    }

    private static final class AmbiguousCall extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        AmbiguousCall(String message) { super(message); }
    }

    private static List<Ast.Expr> bind(List<Ast.Expr> arguments, int arity, List<Ast.Param> params,
                                       java.util.function.Predicate<String> isBound, String label) {
        List<String> names = DirectNamedCallV1.names(params);
        List<Ast.Expr> written = new ArrayList<>(params.size());
        Set<Integer> given = new HashSet<>();
        Set<Integer> left = new HashSet<>();
        boolean byName = false;
        int position = 0;
        for (Ast.Expr argument : arguments) {
            int slot;
            if (argument instanceof Ast.SpreadExpr) {
                if (byName || arguments.size() != 1) {
                    throw new IllegalArgumentException("E_DEFAULT_SPREAD: " + label
                            + " cannot leave out arguments next to a spread of several values");
                }
                for (int i = 0; i < arity; i++) given.add(i);
                written.add(argument);
                continue;
            }
            if (argument instanceof Ast.NamedArgExpr named) {
                slot = names.indexOf(named.name());
                if (slot < 0) throw new IllegalArgumentException("E_NAMED_UNKNOWN: unknown named argument '" + named.name() + "'");
                byName = true;
            } else {
                slot = position++;
            }
            if (given.contains(slot) || left.contains(slot)) {
                throw new IllegalArgumentException("E_NAMED_DUPLICATE: duplicate binding for parameter '" + names.get(slot) + "'");
            }
            if (isHole(DirectNamedCallV1.value(argument), isBound)) {
                if (params.get(slot).defaultValue() == null) {
                    throw new IllegalArgumentException(
                            label + " cannot leave out required parameter '" + names.get(slot) + "'");
                }
                left.add(slot);
                byName = true; // a later position no longer matches its place in the list
                continue;
            }
            given.add(slot);
            written.add(byName && !(argument instanceof Ast.NamedArgExpr)
                    ? new Ast.NamedArgExpr(names.get(slot), argument) : argument);
        }
        for (int slot = 0; slot < params.size(); slot++) {
            if (given.contains(slot)) continue;
            Ast.Expr value = params.get(slot).defaultValue();
            if (value == null) {
                throw new IllegalArgumentException(
                        "E_NAMED_MISSING: " + label + " is missing required argument '" + names.get(slot) + "'");
            }
            // Each call gets its own nodes: later passes attach facts to a node, not to its value.
            written.add(byName ? new Ast.NamedArgExpr(names.get(slot), copy(value)) : copy(value));
        }
        return written;
    }

    /** A fresh copy of a default value; {@code Parser.parseDefaultValue} admits only these forms. */
    private static Ast.Expr copy(Ast.Expr value) {
        return switch (value) {
            case Ast.LiteralExpr literal -> new Ast.LiteralExpr(literal.value());
            case Ast.NameExpr name -> new Ast.NameExpr(name.name());
            case Ast.UnaryExpr unary -> new Ast.UnaryExpr(unary.operator(), copy(unary.operand()));
            case Ast.CallExpr some -> new Ast.CallExpr(copy(some.callee()), List.of(copy(some.arguments().getFirst())));
            default -> throw new IllegalStateException("not a default value: " + value.getClass());
        };
    }
}
