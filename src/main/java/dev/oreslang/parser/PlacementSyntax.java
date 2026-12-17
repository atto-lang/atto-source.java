package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;

/** Syntax-only sidecar. Never a guest expression or admission authority. */
public final class PlacementSyntax<T> {
    public enum Target { TASK, ACTOR }
    public enum Field { AFFINITY, TELEMETRY, MAX_PARALLELISM }
    public record Entry<T>(Field field, T expression) {
        public Entry { Objects.requireNonNull(field); Objects.requireNonNull(expression); }
    }
    private final List<Entry<T>> fields;
    private final T policy;
    private PlacementSyntax(List<Entry<T>> fields, T policy) {
        this.fields = List.copyOf(fields);
        this.policy = policy;
    }
    public List<Entry<T>> fields() { return fields; }
    public T policy() { return policy; }
    public boolean empty() { return fields.isEmpty() && policy == null; }
    public static <T> PlacementSyntax<T> named(T policy) {
        return new PlacementSyntax<>(List.of(), Objects.requireNonNull(policy));
    }
    public static final class Builder<T> {
        private final Target target;
        private final EnumSet<Field> seen = EnumSet.noneOf(Field.class);
        private final List<Entry<T>> entries = new ArrayList<>(3);
        public Builder(Target target) { this.target = Objects.requireNonNull(target); }
        public Field field(String key) {
            Field field = switch (key) {
                case "affinity" -> Field.AFFINITY;
                case "telemetry" -> Field.TELEMETRY;
                case "max_parallelism" -> Field.MAX_PARALLELISM;
                default -> throw new IllegalArgumentException("E_PLACEMENT_FIELD: " + key);
            };
            if (target == Target.TASK && field == Field.MAX_PARALLELISM)
                throw new IllegalArgumentException("E_PLACEMENT_ACTOR_ONLY: " + key);
            if (seen.contains(field))
                throw new IllegalArgumentException("E_PLACEMENT_DUPLICATE: " + key);
            return field;
        }
        public void add(Field field, T expression) {
            Entry<T> entry = new Entry<>(field, expression);
            if (target == Target.TASK && field == Field.MAX_PARALLELISM)
                throw new IllegalArgumentException("E_PLACEMENT_ACTOR_ONLY");
            if (!seen.add(field)) throw new IllegalArgumentException("E_PLACEMENT_DUPLICATE");
            entries.add(entry);
        }
        public PlacementSyntax<T> finish() { return new PlacementSyntax<>(entries, null); }
    }
}
