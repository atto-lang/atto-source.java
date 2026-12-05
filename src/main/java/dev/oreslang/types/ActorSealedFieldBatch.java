package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

/** Static metadata only. Caller authenticates and freezes the source schema.
 * No runtime authority, source admission, or partial proof publication. */
final class ActorSealedFieldBatch {
    private ActorSealedFieldBatch() {}

    static Optional<List<String>> verify(Identity required, Identity actual,
            boolean actorContract, boolean sealedAttachment, List<Requirement> requirements,
            List<Field> fields, List<String> methods) {
        if (required == null || !required.equals(actual) || !actorContract || !sealedAttachment
                || requirements == null || requirements.isEmpty() || fields == null || methods == null)
            return Optional.empty();
        var methodNames = new HashSet<String>();
        for (String method : methods) {
            if (method == null || method.isBlank()) return Optional.empty();
            methodNames.add(method);
        }
        var storage = new HashMap<String, Field>();
        for (Field field : fields) {
            if (field == null || storage.putIfAbsent(field.name(), field) != null) return Optional.empty();
        }
        var seen = new HashSet<String>();
        var proofs = new ArrayList<String>();
        for (Requirement req : requirements) {
            if (req == null || req.borrowed() || req.generic()
                    || (req.binding() == Binding.LET && req.mutableReferent())
                    || !seen.add(req.name()) || methodNames.contains(req.name())) return Optional.empty();
            Field field = storage.get(req.name());
            if (field == null || !field.initialized() || field.type() != req.type()
                    || field.binding() != req.binding()) return Optional.empty();
            proofs.add(req.name());
        }
        return Optional.of(List.copyOf(proofs));
    }
}
