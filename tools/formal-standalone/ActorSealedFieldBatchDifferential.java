package dev.oreslang.types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

/** Bounded differential against the actual static batch witness, not runtime authority. */
public final class ActorSealedFieldBatchDifferential {
    private static final Identity OWNER = new Identity("pkg", "ns", "Actor");
    private static long checks, accepted;
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    // Independent scan oracle: deliberately no maps, sets or production predicate calls.
    private static Optional<List<String>> oracle(List<Requirement> reqs, List<Field> fields, List<String> methods) {
        if (reqs.isEmpty()) return Optional.empty();
        for (String method : methods) if (method == null || method.isBlank()) return Optional.empty();
        for (int i = 0; i < fields.size(); i++) {
            Field f = fields.get(i);
            if (f == null) return Optional.empty();
            for (int j = 0; j < i; j++) if (f.name().equals(fields.get(j).name())) return Optional.empty();
        }
        var names = new ArrayList<String>();
        for (Requirement r : reqs) {
            if (r == null || r.borrowed() || r.generic() || r.binding() == Binding.LET && r.mutableReferent()) return Optional.empty();
            if (names.contains(r.name()) || methods.contains(r.name())) return Optional.empty();
            int valid = 0;
            for (Field f : fields) if (f.name().equals(r.name()) && f.initialized()
                    && f.type() == r.type() && f.binding() == r.binding()) valid++;
            if (valid != 1) return Optional.empty();
            names.add(r.name());
        }
        return Optional.of(List.copyOf(names));
    }
    private static void compare(List<Requirement> reqs, List<Field> fields, List<String> methods) {
        var expected = oracle(reqs, fields, methods);
        var actual = ActorSealedFieldBatch.verify(OWNER, OWNER, true, true, reqs, fields, methods);
        require(expected.equals(actual), "differential disagreement: " + reqs + " / " + fields + " / " + methods);
        checks++;
        if (actual.isPresent()) {
            accepted++;
            try { actual.orElseThrow().clear(); throw new AssertionError("mutable proof"); }
            catch (UnsupportedOperationException expectedFailure) { /* immutable */ }
        }
    }
    public static void main(String[] args) {
        var reqs = new ArrayList<Requirement>();
        var fields = new ArrayList<Field>();
        for (String name : List.of("x", "y")) for (Scalar type : Scalar.values()) for (Binding binding : Binding.values()) {
            reqs.add(new Requirement(name, type, binding, false, false, false));
            for (boolean initialized : List.of(false, true)) fields.add(new Field(name, type, binding, initialized));
        }
        var batches = new ArrayList<List<Requirement>>();
        batches.add(List.of());
        for (Requirement a : reqs) {
            batches.add(List.of(a));
            for (Requirement b : reqs) batches.add(List.of(a, b));
        }
        var schemas = new ArrayList<List<Field>>();
        schemas.add(List.of());
        for (Field a : fields) {
            schemas.add(List.of(a));
            for (Field b : fields) schemas.add(List.of(a, b));
        }
        for (var batch : batches) for (var schema : schemas)
            for (var methods : List.of(List.<String>of(), List.of("x"), List.of("y"), List.of("x", "y")))
                compare(batch, schema, methods);
        var x = new Requirement("x", Scalar.INT, Binding.LET, false, false, false);
        var y = new Requirement("y", Scalar.BOOL, Binding.VAL, false, false, false);
        var sx = new Field("x", Scalar.INT, Binding.LET, true);
        var sy = new Field("y", Scalar.BOOL, Binding.VAL, true);
        var storage = List.of(sx, sy);
        var batch = List.of(x, y);
        int negative = 0;
        for (var owner : List.of(new Identity("other", "ns", "Actor"), new Identity("pkg", "other", "Actor"), new Identity("pkg", "ns", "Other"))) {
            require(ActorSealedFieldBatch.verify(OWNER, owner, true, true, batch, storage, List.of()).isEmpty(), "foreign owner"); negative++;
        }
        require(ActorSealedFieldBatch.verify(OWNER, OWNER, false, true, batch, storage, List.of()).isEmpty(), "ordinary contract"); negative++;
        require(ActorSealedFieldBatch.verify(OWNER, OWNER, true, false, batch, storage, List.of()).isEmpty(), "unsealed attachment"); negative++;
        for (var bad : List.of(new Requirement("y", Scalar.BOOL, Binding.VAL, true, false, false),
                new Requirement("y", Scalar.BOOL, Binding.VAL, false, true, false),
                new Requirement("x", Scalar.INT, Binding.LET, false, false, true))) {
            var prefix = bad.name().equals("x") ? y : x;
            compare(List.of(prefix, bad), storage, List.of()); negative++;
            compare(List.of(bad, prefix), storage, List.of()); negative++;
        }
        // Duplicate unrelated schema names also invalidate the entire batch.
        var z = new Field("z", Scalar.INT, Binding.LET, true);
        compare(batch, List.of(sx, sy, z, z), List.of()); negative++;
        compare(batch, storage, List.of("")); negative++;
        compare(batch, storage, Collections.singletonList(null)); negative++;
        require(ActorSealedFieldBatch.verify(OWNER, OWNER, true, true, batch, storage, List.of()).orElseThrow().equals(List.of("x", "y")), "ordered proof");
        require(ActorSealedFieldBatch.verify(OWNER, OWNER, true, true, List.of(y, x), storage, List.of()).orElseThrow().equals(List.of("y", "x")), "reordered proof");
        require(checks == 79725 && accepted > 0 && negative == 14, "coverage count: " + checks + "/" + accepted + "/" + negative);
        System.out.printf("ACTOR_SEALED_BATCH_DIFFERENTIAL_PASS cases=%d accepted=%d rejected=%d extra_negative=%d%n", checks, accepted, checks-accepted, negative);
    }
}
