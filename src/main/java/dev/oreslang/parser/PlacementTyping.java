package dev.oreslang.parser;

import java.util.Objects;
import java.util.function.Function;

/** Host-side candidate boundary. Resolver must map authenticated nominal types,
 * not guest-controlled strings; this is not wired to the production checker. */
public final class PlacementTyping {
    private PlacementTyping() {}
    public enum Kind { AFFINITY, BOOL, PARALLELISM, TASK_POLICY, ACTOR_POLICY, OTHER }
    public static final class Typed<T> {
        private final PlacementSyntax.Target target;
        private final PlacementSyntax<T> syntax;
        private Typed(PlacementSyntax.Target target, PlacementSyntax<T> syntax) {
            this.target = target;
            this.syntax = syntax;
        }
        public PlacementSyntax.Target target() { return target; }
        public PlacementSyntax<T> syntax() { return syntax; }
    }
    public static <T> Typed<T> check(PlacementSyntax.Target target,
            PlacementSyntax<T> syntax, Function<T, Kind> resolve) {
        Objects.requireNonNull(target);
        Objects.requireNonNull(syntax);
        Objects.requireNonNull(resolve);
        if (syntax.policy() != null) {
            Kind expected = target == PlacementSyntax.Target.TASK ? Kind.TASK_POLICY : Kind.ACTOR_POLICY;
            require(resolve.apply(syntax.policy()), expected);
        }
        for (var entry : syntax.fields()) {
            Kind expected = switch (entry.field()) {
                case AFFINITY -> Kind.AFFINITY;
                case TELEMETRY -> Kind.BOOL;
                case MAX_PARALLELISM -> {
                    if (target == PlacementSyntax.Target.TASK)
                        throw new IllegalArgumentException("E_PLACEMENT_ACTOR_ONLY");
                    yield Kind.PARALLELISM;
                }
            };
            require(resolve.apply(entry.expression()), expected);
        }
        return new Typed<>(target, syntax);
    }
    private static void require(Kind actual, Kind expected) {
        if (actual != expected) throw new IllegalArgumentException("E_PLACEMENT_TYPE: expected " + expected);
    }
}
