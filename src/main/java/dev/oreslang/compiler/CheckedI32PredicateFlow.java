package dev.oreslang.compiler;

import java.util.Optional;
import java.util.function.BinaryOperator;
import java.util.function.Function;

/** Composes sound predicate refinements; an empty Optional is unreachable. */
final class CheckedI32PredicateFlow {
    private CheckedI32PredicateFlow() {}
    static <S> Optional<S> compose(S input, boolean conjunction, boolean truth,
            Function<S, Optional<S>> left, Function<S, Optional<S>> right,
            BinaryOperator<S> hull) {
        Optional<S> a = left.apply(input);
        if (conjunction == truth) return a.flatMap(right);
        Optional<S> b = right.apply(input);
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        return Optional.of(hull.apply(a.orElseThrow(), b.orElseThrow()));
    }
}
