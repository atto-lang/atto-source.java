package dev.oreslang.runtime;

import java.util.List;
import java.util.Objects;

/**
 * Actual guest nominal enum representation. The interpreter constructs and
 * checks these values against its own compiler registry. Host construction is
 * not a capability or CONTROL authentication mechanism.
 *
 * Only the nullary and exact immutable scalar subset is eligible for trusted
 * local actor transport. Other payloads retain their existing guest semantics
 * but are never treated as transport scalars.
 */
public record NominalEnumValue(
        String ownerUnitId,
        String enumName,
        String variant,
        int tag,
        Object payload) implements OresMutex.SharedState {
    public NominalEnumValue {
        Objects.requireNonNull(ownerUnitId, "ownerUnitId");
        Objects.requireNonNull(enumName, "enumName");
        Objects.requireNonNull(variant, "variant");
        if (tag < 1) throw new IllegalArgumentException("invalid nominal enum tag");
    }

    @Override public Iterable<?> sharedStateChildren() {
        return payload == null ? List.of() : List.of(payload);
    }

    boolean isTrustedLocalActorScalar() {
        // No subclassable Number, collections, ActorRef, arbitrary host
        // objects or nested enum graph can masquerade as an immutable scalar.
        return payload == null || payload instanceof Long
                || payload instanceof Integer || payload instanceof Boolean
                || payload instanceof String;
    }

    long transportLogicalBytes() {
        if (!isTrustedLocalActorScalar()) {
            throw new IllegalArgumentException("nominal enum payload is not a trusted local actor scalar");
        }
        long bytes = 160L + 2L * ((long) ownerUnitId.length()
                + enumName.length() + variant.length());
        return bytes + (payload instanceof String text ? 40L + 2L * text.length()
                : payload == null ? 8L : 24L);
    }

    @Override public String toString() {
        String name = enumName + "." + variant;
        return payload == null ? name : name + "(" + payload + ")";
    }
}
