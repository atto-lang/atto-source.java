package dev.oreslang.types;

import java.util.List;
import java.util.Objects;

/**
 * Compiler-side scalar field-obligation predicate. Package-private, metadata
 * only: the caller must authenticate schema/contract identity independently.
 * It neither checks initializers' expression types nor grants runtime loans.
 * Not wired to source admission until standalone actor state is represented.
 */
final class ActorSealedFieldObligation {
    private ActorSealedFieldObligation() {}

    enum Scalar { INT, BOOL }
    enum Binding { LET, VAL }

    record Identity(String packageIdentity, String namespace, String actor) {
        Identity {
            for (String part : new String[]{packageIdentity, namespace, actor}) {
                if (part == null || part.isBlank()) {
                    throw new IllegalArgumentException("missing nominal identity component");
                }
            }
        }
    }
    record Requirement(String name, Scalar type, Binding binding, boolean borrowed,
                       boolean generic, boolean mutableReferent) {
        Requirement {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("missing required field name");
            Objects.requireNonNull(type, "required scalar type");
            Objects.requireNonNull(binding, "required binding");
        }
    }
    record Field(String name, Scalar type, Binding binding, boolean initialized) {
        Field {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("missing storage field name");
            Objects.requireNonNull(type, "storage scalar type");
            Objects.requireNonNull(binding, "storage binding");
        }
    }

    /**
     * Requires an immutable, authenticated schema snapshot from the caller.
     * Count name matches, not just valid matches; a valid field cannot hide a
     * second invalid field with the same name. This matches the SMT induction.
     * Other schema-wide invariants (e.g. unrelated duplicate names) remain
     * the responsibility of the schema validator.
     */
    static boolean admits(Identity requiredOwner, Identity storageOwner,
                          boolean actorContract, boolean sealedAttachment,
                          boolean duplicateRequirement, boolean methodCollision,
                          Requirement required, List<Field> snapshot) {
        Objects.requireNonNull(requiredOwner, "required owner");
        Objects.requireNonNull(storageOwner, "storage owner");
        Objects.requireNonNull(required, "required field");
        Objects.requireNonNull(snapshot, "schema snapshot");
        if (!requiredOwner.equals(storageOwner) || !actorContract || !sealedAttachment
                || duplicateRequirement || methodCollision || required.borrowed() || required.generic()
                || (required.binding() == Binding.LET && required.mutableReferent())) return false;
        int matches = 0;
        boolean valid = false;
        for (Field field : snapshot) {
            Objects.requireNonNull(field, "schema field");
            if (!required.name().equals(field.name())) continue;
            matches = Math.min(2, matches + 1);
            valid |= field.initialized() && required.type() == field.type()
                    && required.binding() == field.binding();
        }
        return matches == 1 && valid;
    }
}
