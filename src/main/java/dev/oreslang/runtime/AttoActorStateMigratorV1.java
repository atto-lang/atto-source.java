package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure field-level state migration for an actor hot upgrade whose state schema
 * changed (spec ch. 27 §3.3, CBC21 HU-M). Shared across backends with
 * atto-source.llvm {@code atto_actor_heap_migrate_v1} and atto-source.rs
 * {@code actor_arena::upgrade_v1}: same status codes, same descriptor grammar.
 *
 * <p>Descriptors use the canonical state string that {@code state_schema_id}
 * hashes: {@code atto.actor.state.v1|<Type>|<i>:<name>:<type>:<mut|let>|...}.
 * The plan classifies each field exactly as atto-borrow-checker.rs #106
 * {@code plan_state_migration} does:</p>
 * <ul>
 *   <li><b>Carry</b>: same name and type (a let/mut flip is still a carry).</li>
 *   <li><b>Initialize</b>: a new field; only admitted when the candidate code
 *       declares an initializer, which the caller's Evaluator runs on restore.</li>
 *   <li><b>Drop</b>: a removed field; only admitted with explicit opt-in,
 *       because it discards acknowledged state.</li>
 *   <li><b>NeedsHandler</b>: a retyped field. Only an {@code upgrade from}
 *       block can convert it (see {@code dev.oreslang.ast.ActorMigration}), so
 *       the derived plan refuses it. Renames are never inferred from names (atto-spec #684).</li>
 * </ul>
 *
 * <p>This class only plans and copies values. It performs no I/O, never
 * touches a heap, and leaves the caller's old values unmodified on every
 * outcome, so a refusal keeps the old state authoritative (CBC21 HU-L2).</p>
 */
public final class AttoActorStateMigratorV1 {

    /** Stable cross-backend status codes ({@code AttoActorHeapUpgradeStatus}). */
    public enum Status {
        OK(0), BUSY(1), RETIRED(2), IDENTITY(3), SHAPE(4), DECLINED(5), NO_MEMORY(6);

        public final int code;

        Status(int code) {
            this.code = code;
        }
    }

    public record Field(int index, String name, String type, boolean mutable) {
        public Field {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }
    }

    public record Descriptor(String actorType, List<Field> fields) {
        static final String PREFIX = "atto.actor.state.v1|";

        public Descriptor {
            Objects.requireNonNull(actorType, "actorType");
            fields = List.copyOf(fields);
        }

        /**
         * Parses the canonical descriptor. Rejects anything that would not
         * re-serialize to the same bytes, so two backends cannot agree on a
         * hash while disagreeing on the field list.
         */
        public static Descriptor parse(String canonical) {
            Objects.requireNonNull(canonical, "canonical");
            if (!canonical.startsWith(PREFIX) || !canonical.endsWith("|")) {
                throw new IllegalArgumentException("not an atto.actor.state.v1 descriptor");
            }
            String[] parts = canonical.substring(PREFIX.length(), canonical.length() - 1).split("\\|", -1);
            String type = parts[0];
            if (type.isEmpty() || type.indexOf(':') >= 0) {
                throw new IllegalArgumentException("invalid actor type");
            }
            List<Field> fields = new ArrayList<>();
            Map<String, Boolean> seen = new HashMap<>();
            for (int i = 1; i < parts.length; i++) {
                String[] f = parts[i].split(":", -1);
                if (f.length != 4 || !f[0].equals(Integer.toString(i - 1))
                        || f[1].isEmpty() || f[2].isEmpty()
                        || !(f[3].equals("mut") || f[3].equals("let"))
                        || seen.put(f[1], Boolean.TRUE) != null) {
                    throw new IllegalArgumentException("invalid field entry " + (i - 1));
                }
                fields.add(new Field(i - 1, f[1], f[2], f[3].equals("mut")));
            }
            Descriptor d = new Descriptor(type, fields);
            if (!d.canonical().equals(canonical)) {
                throw new IllegalArgumentException("descriptor is not canonical");
            }
            return d;
        }

        public String canonical() {
            StringBuilder s = new StringBuilder(PREFIX).append(actorType).append('|');
            for (Field f : fields) {
                s.append(f.index()).append(':').append(f.name()).append(':').append(f.type())
                        .append(':').append(f.mutable() ? "mut" : "let").append('|');
            }
            return s.toString();
        }

        /** Name to type, in declaration order. */
        Map<String, String> types() {
            Map<String, String> types = new LinkedHashMap<>();
            for (Field f : fields) types.put(f.name(), f.type());
            return types;
        }

        Field field(String name) {
            for (Field f : fields) if (f.name().equals(name)) return f;
            return null;
        }
    }

    public sealed interface Step permits Carry, Initialize, Drop, NeedsHandler {
        String name();
    }

    public record Carry(String name) implements Step { }

    public record Initialize(String name) implements Step { }

    public record Drop(String name) implements Step { }

    public record NeedsHandler(String name, String oldType, String newType) implements Step { }

    /** New-field steps in new-descriptor order, then drops in old order. */
    public record Plan(List<Step> steps) {
        public Plan {
            steps = List.copyOf(steps);
        }

        /** Automatic: no step needs a handler (drops still need opt-in). */
        public boolean automatic() {
            return steps.stream().noneMatch(s -> s instanceof NeedsHandler);
        }

        /** The old version can read the new state without a reverse migrator. */
        public boolean rollbackAutomatic() {
            return automatic() && steps.stream().noneMatch(s -> s instanceof Drop);
        }
    }

    /**
     * @param carried    values for carried fields, keyed by name, in new-descriptor order
     * @param initialize new fields whose declared initializers the candidate must run
     * @param detail     the first reason for a refusal, else empty
     */
    public record Result(Status status, Map<String, Object> carried, List<String> initialize,
                         Plan plan, String detail) {
        public Result {
            Objects.requireNonNull(status, "status");
            carried = Collections.unmodifiableMap(new LinkedHashMap<>(carried));
            initialize = List.copyOf(initialize);
            Objects.requireNonNull(detail, "detail");
        }

        static Result refuse(Status status, Plan plan, String detail) {
            return new Result(status, Map.of(), List.of(), plan, detail);
        }
    }

    private AttoActorStateMigratorV1() {
    }

    /** Field classification only; independent of values and opt-ins. */
    public static Plan plan(Descriptor oldState, Descriptor newState) {
        List<Step> steps = new ArrayList<>();
        for (Field nf : newState.fields()) {
            Field of = oldState.field(nf.name());
            if (of == null) {
                steps.add(new Initialize(nf.name()));
            } else if (of.type().equals(nf.type())) {
                steps.add(new Carry(nf.name()));
            } else {
                steps.add(new NeedsHandler(nf.name(), of.type(), nf.type()));
            }
        }
        for (Field of : oldState.fields()) {
            if (newState.field(of.name()) == null) steps.add(new Drop(of.name()));
        }
        return new Plan(steps);
    }

    /**
     * Plans and performs the value side of a schema-changing upgrade.
     *
     * @param oldValues     the old snapshot: exactly the old descriptor's fields,
     *                      in order, as {@code Long}/{@code Boolean}/{@code String}, or an enum value
     * @param initializable new fields for which the candidate declares an initializer
     * @param explicitDrops removed fields the deployer explicitly agreed to discard
     */
    public static Result migrate(String oldDescriptor, String newDescriptor,
                                 Map<String, ?> oldValues,
                                 Set<String> initializable, Set<String> explicitDrops) {
        Objects.requireNonNull(oldValues, "oldValues");
        Objects.requireNonNull(initializable, "initializable");
        Objects.requireNonNull(explicitDrops, "explicitDrops");
        Descriptor oldState;
        Descriptor newState;
        try {
            oldState = Descriptor.parse(oldDescriptor);
            newState = Descriptor.parse(newDescriptor);
        } catch (IllegalArgumentException e) {
            return Result.refuse(Status.SHAPE, new Plan(List.of()), e.getMessage());
        }
        if (!oldState.actorType().equals(newState.actorType())) {
            return Result.refuse(Status.IDENTITY, new Plan(List.of()), "actor type changed");
        }
        Plan plan = plan(oldState, newState);
        String valueError = checkValues(oldState, oldValues);
        if (valueError != null) return Result.refuse(Status.SHAPE, plan, valueError);

        LinkedHashMap<String, Object> carried = new LinkedHashMap<>();
        List<String> initialize = new ArrayList<>();
        for (Step step : plan.steps()) {
            switch (step) {
                case Carry c -> carried.put(c.name(), oldValues.get(c.name()));
                case Initialize i -> {
                    if (!initializable.contains(i.name())) {
                        return Result.refuse(Status.SHAPE, plan, "new field " + i.name() + " has no initializer");
                    }
                    initialize.add(i.name());
                }
                case Drop d -> {
                    if (!explicitDrops.contains(d.name())) {
                        return Result.refuse(Status.SHAPE, plan, "removed field " + d.name() + " needs explicit drop");
                    }
                }
                case NeedsHandler h -> {
                    return Result.refuse(Status.SHAPE, plan,
                            "field " + h.name() + " retyped " + h.oldType() + " -> " + h.newType() + " needs a handler");
                }
            }
        }
        for (String name : explicitDrops) {
            if (oldState.field(name) == null || newState.field(name) != null) {
                return Result.refuse(Status.SHAPE, plan, "explicit drop of " + name + " is not a removed field");
            }
        }
        return new Result(Status.OK, carried, initialize, plan, "");
    }

    private static String checkValues(Descriptor state, Map<String, ?> values) {
        if (values.size() != state.fields().size()) return "snapshot field count differs from descriptor";
        int i = 0;
        for (Map.Entry<String, ?> e : values.entrySet()) {
            Field f = state.fields().get(i++);
            if (!f.name().equals(e.getKey())) return "snapshot field order differs at " + f.name();
            Object v = e.getValue();
            boolean ok = switch (f.type()) {
                case "int" -> v instanceof Long;
                case "bool" -> v instanceof Boolean;
                case "String" -> v instanceof String;
                case "double" -> v instanceof Double;
                // NAME#DIGEST is an enum and its definition.
                // An array is a list, and an InvertedArray a map of columns.
                default -> f.type().startsWith("Array<") ? v instanceof List<?>
                        : f.type().startsWith("InvertedArray<") ? v instanceof Map<?, ?>
                        : f.type().startsWith("ActorRef<") ? v instanceof ActorRuntime.ActorRef<?>
                        : v instanceof NominalEnumValue value
                        && f.type().startsWith(value.enumName() + "#");
            };
            if (!ok) return "snapshot value for " + f.name() + " is not a v1 " + f.type();
        }
        return null;
    }
}
