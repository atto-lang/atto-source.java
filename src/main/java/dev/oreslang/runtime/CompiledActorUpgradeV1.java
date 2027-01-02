package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Hot-upgrade support for one directly compiled actor type. The compiler emits
 * one instance per actor class, built from constants, so no source, AST or
 * interpreter is needed to upgrade it.
 *
 * <p>The state, DATA and CONTROL strings and the migration rules are the ones
 * the other backends use: carry a field with the same name and type, initialize
 * a new field from its literal, and refuse to remove, rename or retype one
 * without an {@code upgrade from} or {@code downgrade to} block that names the
 * fields of the other version.
 * Java-only suffixes, including {@code java.direct}, keep a directly compiled
 * actor from switching to an interpreted one.</p>
 */
public final class CompiledActorUpgradeV1 {
    /** One {@code state} field. {@code initial} is its literal: Long, Boolean or String. */
    public record Field(String name, String type, boolean mutable, Object initial) {
        public Field {
            Objects.requireNonNull(name, "name");
            boolean typed = switch (type) {
                case "int" -> initial instanceof Long;
                case "bool" -> initial instanceof Boolean;
                case "String" -> initial instanceof String;
                default -> false;
            };
            if (!typed) throw new IllegalArgumentException("compiled state field is not a v1 scalar: " + name);
        }
    }

    /**
     * One {@code upgrade from} block, or {@code downgrade to} if {@code reverse}.
     *
     * @param other    the other version's fields, name and type
     * @param computed the fields that it computes; {@link Computed} has their code
     * @param dropped  the fields that it gives up
     */
    public record Block(boolean reverse, List<Map.Entry<String, String>> other, Set<String> computed, Set<String> dropped) {
        public Block {
            other = List.copyOf(other);
            computed = Set.copyOf(computed);
            dropped = Set.copyOf(dropped);
        }

        private Map<String, String> schema() {
            Map<String, String> schema = new LinkedHashMap<>();
            other.forEach(field -> schema.put(field.getKey(), field.getValue()));
            return schema;
        }
    }

    /** The compiled assignments of all blocks: the value of {@code field} in block {@code block}, from the old values. */
    @FunctionalInterface public interface Computed {
        Object value(int block, String field, Map<String, Object> from);
    }

    private final String actorType;
    private final boolean serial;
    private final List<Block> blocks;
    private final List<Field> fields;
    private final List<SourceActorCheckpointCodecV1.Field> layout;
    private final Set<String> names = new LinkedHashSet<>();
    private final Set<String> immutable = new LinkedHashSet<>();
    private final String descriptor;
    private final ActorRuntime.SourceUpgradeIdentity identity;
    private final ActorRuntime.CrossBackendImageIds crossBackendIds;

    public CompiledActorUpgradeV1(String actorType, String codeSha256, ActorRuntime.ActorKind kind,
            boolean serial, boolean unaryHttp, String messageType, String resultType, List<Field> fields, List<Block> blocks) {
        this.blocks = List.copyOf(blocks);
        this.actorType = Objects.requireNonNull(actorType, "actorType");
        this.serial = serial;
        this.fields = List.copyOf(fields);
        this.layout = codecFields(this.fields.stream().map(f -> Map.entry(f.name(), f.type())).toList());
        List<AttoActorStateMigratorV1.Field> described = new ArrayList<>();
        for (Field field : this.fields) {
            names.add(field.name());
            if (!field.mutable()) immutable.add(field.name());
            described.add(new AttoActorStateMigratorV1.Field(
                    described.size(), field.name(), field.type(), field.mutable()));
        }
        this.descriptor = new AttoActorStateMigratorV1.Descriptor(actorType, described).canonical();
        String protocol = "atto.actor.protocol.v1|" + actorType + "|on_message(" + messageType + ")->" + resultType;
        String control = "atto.actor.control.v1|parent=runtime-root|child=" + actorType
                + "|emits=ready,stopped,panic|accepts=init,stop|restart=new-incarnation";
        this.identity = new ActorRuntime.SourceUpgradeIdentity(codeSha256,
                SourceActorCheckpointCodecV1.digest(descriptor),
                SourceActorCheckpointCodecV1.digest(protocol),
                SourceActorCheckpointCodecV1.digest(control + "|java.direct|java.kind=" + kind
                        + (serial ? "|java.serial" : "|java.reentrant") + (unaryHttp ? "|java.unaryHttp" : "")),
                descriptor, names, schemas(false), schemas(true), null);
        this.crossBackendIds = ActorRuntime.CrossBackendImageIds.of(descriptor, protocol, control);
    }

    private Set<Map<String, String>> schemas(boolean reverse) {
        return blocks.stream().filter(block -> block.reverse() == reverse).map(Block::schema).collect(java.util.stream.Collectors.toSet());
    }

    /** The block for that version's fields, or -1. */
    private int block(boolean reverse, AttoActorStateMigratorV1.Descriptor other) {
        for (int index = 0; index < blocks.size(); index++)
            if (blocks.get(index).reverse() == reverse && blocks.get(index).schema().equals(other.types())) return index;
        return -1;
    }

    public ActorRuntime.SourceUpgradeIdentity identity(String type) {
        requireType(type);
        return identity;
    }

    public ActorRuntime.CrossBackendImageIds crossBackendIds(String type) {
        requireType(type);
        return crossBackendIds;
    }

    /** Checkpoint drained state on the actor's own turn. {@code scalars} is null for a stateless actor. */
    public byte[] snapshot(String type, SharedCodeImageStore.CodeImage image,
            ActorRuntime.ActorOwnedGuestState state, CompiledScalarState scalars,
            ActorRuntime.ActorContext<Object> context) {
        requireOwner(type, image, context);
        if (!state.ownerActorId().equals(context.self().id()) || (scalars == null) != fields.isEmpty())
            throw new SecurityException("compiled actor checkpoint state mismatch");
        return SourceActorCheckpointCodecV1.encode(layout, scalars == null ? Map.of() : scalars.snapshot(fields));
    }

    /** Rebuild state saved under this exact schema. Returns null for a stateless actor. */
    public CompiledScalarState restore(String type, SharedCodeImageStore.CodeImage image,
            byte[] snapshot, ActorRuntime.ActorContext<Object> context) {
        requireOwner(type, image, context);
        return allocate(image, SourceActorCheckpointCodecV1.decode(layout, snapshot));
    }

    /** Rebuild state saved under an older schema. {@code on_start} does not run again. */
    public CompiledScalarState migrate(String type, SharedCodeImageStore.CodeImage image,
            String fromDescriptor, byte[] snapshot, Computed computed, ActorRuntime.ActorContext<Object> context) {
        requireOwner(type, image, context);
        var from = AttoActorStateMigratorV1.Descriptor.parse(fromDescriptor);
        var old = SourceActorCheckpointCodecV1.decode(layoutOf(from), snapshot);
        int index = block(false, from);
        if (index >= 0) {
            Block block = blocks.get(index);
            Map<String, String> before = block.schema();
            Map<String, Object> values = new LinkedHashMap<>();
            for (Field field : fields) {
                boolean carried = field.type().equals(before.get(field.name())) && !block.dropped().contains(field.name());
                values.put(field.name(), block.computed().contains(field.name()) ? computed.value(index, field.name(), old)
                        : carried ? old.get(field.name()) : field.initial());
            }
            return allocate(image, values);
        }
        var result = AttoActorStateMigratorV1.migrate(fromDescriptor, descriptor, old, names, Set.of());
        if (result.status() != AttoActorStateMigratorV1.Status.OK)
            throw new IllegalStateException("compiled actor state migration refused (" + result.status()
                    + "/" + result.status().code + "): " + result.detail());
        Map<String, Object> values = new LinkedHashMap<>();
        for (Field field : fields)
            values.put(field.name(), result.carried().getOrDefault(field.name(), field.initial()));
        return allocate(image, values);
    }

    /** This version's checkpoint as the one that version {@code toDescriptor} would have written. */
    public byte[] downgrade(String type, SharedCodeImageStore.CodeImage image,
            String toDescriptor, byte[] snapshot, Computed computed, ActorRuntime.ActorContext<Object> context) {
        requireOwner(type, image, context);
        var to = AttoActorStateMigratorV1.Descriptor.parse(toDescriptor);
        int index = block(true, to);
        if (index < 0) throw new IllegalStateException("actor has no 'downgrade to' block for that state");
        Map<String, Object> present = SourceActorCheckpointCodecV1.decode(layout, snapshot), values = new LinkedHashMap<>();
        for (var field : to.fields())
            values.put(field.name(), blocks.get(index).computed().contains(field.name())
                    ? computed.value(index, field.name(), present) : present.get(field.name()));
        return SourceActorCheckpointCodecV1.encode(layoutOf(to), values);
    }

    /** What the next incarnation of a failed actor starts from. Every value is immutable. */
    public Object committed(CompiledScalarState state) { return Map.copyOf(state.snapshot(fields)); }

    /** The state of the next incarnation of a failed actor. */
    @SuppressWarnings("unchecked")
    public CompiledScalarState restart(String type, SharedCodeImageStore.CodeImage image,
            Object committed, ActorRuntime.ActorContext<Object> context) {
        requireOwner(type, image, context);
        return allocate(image, (Map<String, Object>) committed);
    }

    private CompiledScalarState allocate(SharedCodeImageStore.CodeImage image, Map<String, Object> values) {
        return fields.isEmpty() ? null
                : CompiledScalarState.allocate(image, actorType, values, immutable, serial);
    }

    private void requireOwner(String type, SharedCodeImageStore.CodeImage image,
            ActorRuntime.ActorContext<Object> context) {
        requireType(type);
        if (context.codeImage().orElse(null) != Objects.requireNonNull(image, "image"))
            throw new SecurityException("compiled actor upgrade must run under its own code image");
    }

    private void requireType(String type) {
        if (!actorType.equals(type)) throw new SecurityException("compiled actor type mismatch");
    }

    private static List<SourceActorCheckpointCodecV1.Field> layoutOf(AttoActorStateMigratorV1.Descriptor version) {
        return codecFields(version.fields().stream().map(f -> Map.entry(f.name(), f.type())).toList());
    }

    private static List<SourceActorCheckpointCodecV1.Field> codecFields(List<Map.Entry<String, String>> fields) {
        return fields.stream().map(f -> new SourceActorCheckpointCodecV1.Field(
                f.getKey(), f.getValue().equals("String") ? "string" : f.getValue())).toList();
    }
}
