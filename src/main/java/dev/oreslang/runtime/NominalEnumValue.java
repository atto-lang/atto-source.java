package dev.oreslang.runtime;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Actual guest nominal enum representation. The interpreter constructs and
 * checks these values against its own compiler registry. Host construction is
 * not a capability or CONTROL authentication mechanism.
 *
 * <p>An enum of plain data is a value: nothing in it can change, so actors may
 * share the object instead of copying it. Plain data is an int, bool, String,
 * double or ActorRef, another such enum, or an immutable record of these. Each
 * value works this out once, from what its payload already knows, so that
 * layers of enums that share a part are not walked again. Other payloads keep
 * their guest semantics but never cross an actor boundary.
 */
public final class NominalEnumValue implements OresMutex.SharedState {
    private final String ownerUnitId;
    private final String enumName;
    private final String variant;
    private final int tag;
    private final Object payload;
    private final boolean plainData;
    private final long payloadBytes;
    private final List<ActorRuntime.ActorRef<?>> actorRefs;

    public NominalEnumValue(String ownerUnitId, String enumName, String variant, int tag, Object payload) {
        this.ownerUnitId = Objects.requireNonNull(ownerUnitId, "ownerUnitId");
        this.enumName = Objects.requireNonNull(enumName, "enumName");
        this.variant = Objects.requireNonNull(variant, "variant");
        if (tag < 1) throw new IllegalArgumentException("invalid nominal enum tag");
        this.tag = tag;
        this.payload = payload;
        Set<ActorRuntime.ActorRef<?>> refs = null;
        long bytes;
        if (payload instanceof PlainRecordValue record) {
            bytes = 24L;
            for (var field : record.plainFields().entrySet()) {
                long each = plainBytes(field.getValue());
                if (each < 0) { bytes = -1L; break; }
                bytes = add(bytes, add(32L + 40L + 2L * field.getKey().length(), each));
                refs = collectRefs(field.getValue(), refs);
            }
        } else {
            bytes = payload == null ? 8L : plainBytes(payload);
            refs = collectRefs(payload, null);
        }
        this.plainData = bytes >= 0;
        this.payloadBytes = bytes;
        this.actorRefs = refs == null || !plainData ? List.of() : List.copyOf(refs);
    }

    public String ownerUnitId() { return ownerUnitId; }
    public String enumName() { return enumName; }
    public String variant() { return variant; }
    public int tag() { return tag; }
    public Object payload() { return payload; }

    /**
     * The size of one plain value, or -1 for anything else. No subclassable
     * Number, collection or host object can pass for an immutable value.
     */
    private static long plainBytes(Object value) {
        if (value instanceof String text) return 40L + 2L * text.length();
        if (value instanceof Long || value instanceof Integer || value instanceof Boolean
                || value instanceof Double) return 24L;
        if (value instanceof ActorRuntime.ActorRef<?>) return 48L;
        if (value instanceof NominalEnumValue nested && nested.plainData) return nested.transportLogicalBytes();
        return -1L;
    }

    private static long add(long left, long right) {
        long sum = left + right;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private static Set<ActorRuntime.ActorRef<?>> collectRefs(Object value, Set<ActorRuntime.ActorRef<?>> refs) {
        List<ActorRuntime.ActorRef<?>> found = value instanceof ActorRuntime.ActorRef<?> ref ? List.of(ref)
                : value instanceof NominalEnumValue nested ? nested.actorRefs : List.of();
        if (found.isEmpty()) return refs;
        if (refs == null) refs = Collections.newSetFromMap(new IdentityHashMap<>());
        refs.addAll(found);
        return refs;
    }

    @Override public Iterable<?> sharedStateChildren() {
        return payload == null ? List.of() : List.of(payload);
    }

    /** Whether the whole value is plain data, which may hold ActorRefs. */
    public boolean isPlainData() { return plainData; }

    /** Every ActorRef anywhere in a plain value. Each boundary that checks an ActorRef must check these. */
    List<ActorRuntime.ActorRef<?>> actorRefs() { return actorRefs; }

    /** Plain data without an ActorRef carries no authority and needs no further check. */
    boolean isTrustedLocalActorScalar() { return plainData && actorRefs.isEmpty(); }

    /** What a full copy would take, which is what a mailbox charges for it. */
    long transportLogicalBytes() {
        if (!plainData) {
            throw new IllegalArgumentException("nominal enum payload is not plain data and cannot cross an actor boundary");
        }
        return add(160L + 2L * ((long) ownerUnitId.length() + enumName.length() + variant.length()), payloadBytes);
    }

    @Override public boolean equals(Object other) {
        return this == other || other instanceof NominalEnumValue that && tag == that.tag
                && ownerUnitId.equals(that.ownerUnitId) && enumName.equals(that.enumName)
                && variant.equals(that.variant) && Objects.equals(payload, that.payload);
    }

    @Override public int hashCode() {
        return 31 * (31 * (31 * (31 * ownerUnitId.hashCode() + enumName.hashCode()) + variant.hashCode()) + tag)
                + Objects.hashCode(payload);
    }

    @Override public String toString() {
        String name = enumName + "." + variant;
        return payload == null ? name : name + "(" + payload + ")";
    }
}
