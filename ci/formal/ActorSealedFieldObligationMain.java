package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

/** Independent cardinality oracle against the actual package-private helper. */
public final class ActorSealedFieldObligationMain {
    private static final Identity OWNER = new Identity("pkg", "billing", "Worker");
    private static final Identity[] OWNERS = {OWNER, new Identity("other", "billing", "Worker"),
            new Identity("pkg", "other", "Worker"), new Identity("pkg", "billing", "Other")};
    private static long checked, accepted;
    private static void require(boolean b) { if (!b) throw new AssertionError("directed check failed"); }
    private static boolean oracle(Identity actual, int flags, Requirement req, List<Field> fields) {
        // Independent exact cardinality calculation, no saturation or early-return logic.
        var named = fields.stream().filter(f -> f.name().equals(req.name())).toList();
        boolean legal = actual.equals(OWNER) && flags == 3 && !req.borrowed() && !req.generic()
                && (req.binding() == Binding.VAL || !req.mutableReferent());
        return legal && named.size() == 1
                && named.getFirst().equals(new Field(req.name(), req.type(), req.binding(), true));
    }
    private static void compare(Identity actual, int flags, Requirement req, List<Field> fields) {
        boolean expected = oracle(actual, flags, req, fields);
        boolean observed = admits(OWNER, actual, (flags & 1) != 0, (flags & 2) != 0,
                (flags & 4) != 0, (flags & 8) != 0, req, List.copyOf(fields));
        if (observed != expected) throw new AssertionError(actual + " " + flags + " " + req + " " + fields);
        checked++;
        if (observed) accepted++;
    }
    private static void enumerate(Requirement req, List<Field> fields, List<Field> alphabet, int left) {
        compare(OWNER, 3, req, fields);
        if (left == 0) return;
        for (Field f : alphabet) {
            fields.add(f);
            enumerate(req, fields, alphabet, left - 1);
            fields.removeLast();
        }
    }
    public static void main(String[] args) {
        List<Field> alphabet = new ArrayList<>();
        for (String name : List.of("counter", "other"))
            for (Scalar type : Scalar.values())
                for (Binding binding : Binding.values())
                    for (boolean initialized : List.of(false, true))
                        alphabet.add(new Field(name, type, binding, initialized));
        for (Scalar type : Scalar.values()) for (Binding binding : Binding.values()) {
            enumerate(new Requirement("counter", type, binding, false, false, false), new ArrayList<>(), alphabet, 4);
            for (Identity actual : OWNERS) for (int flags = 0; flags < 16; flags++)
                for (boolean borrowed : List.of(false, true)) for (boolean generic : List.of(false, true))
                    for (boolean mutable : List.of(false, true)) {
                        var req = new Requirement("counter", type, binding, borrowed, generic, mutable);
                        var good = new Field("counter", type, binding, true);
                        compare(actual, flags, req, List.of(good));
                    }
        }
        require(checked == 281668 && accepted == 9034);
        var req = new Requirement("counter", Scalar.INT, Binding.LET, false, false, false);
        var good = new Field("counter", Scalar.INT, Binding.LET, true);
        var invalid = new Field("counter", Scalar.INT, Binding.LET, false);
        var other = new Field("other", Scalar.INT, Binding.LET, true);
        var longSchema = new ArrayList<>(Collections.nCopies(1_048_576, other));
        longSchema.add(good);
        compare(OWNER, 3, req, longSchema);
        require(admits(OWNER, OWNER, true, true, false, false, req, longSchema));
        longSchema.add(invalid);
        compare(OWNER, 3, req, longSchema);
        require(!admits(OWNER, OWNER, true, true, false, false, req, longSchema));
        System.out.println("ACTOR_SEALED_FIELD_HELPER cases=" + checked + " accepted=" + accepted + " rejected=" + (checked - accepted));
    }
}
