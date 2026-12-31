import java.util.*;

/** Standalone reference correspondence, not compiler or runtime refinement. */
public final class ActorSealedFieldScanMain {
    record Slot(String name, int type, int binding, boolean initialized) {}
    record Required(String name, int type, int binding) {}
    static boolean scan(Required req, List<Slot> slots) {
        int count = 0;
        boolean valid = false;
        for (Slot s : slots) {
            boolean hit = req.name().equals(s.name());
            if (hit) {
                count = Math.min(2, count + 1);
                valid |= s.initialized() && s.type() == req.type() && s.binding() == req.binding();
            }
        }
        return count == 1 && valid;
    }
    static boolean oracle(Required req, List<Slot> slots) {
        List<Slot> named = slots.stream().filter(s -> req.name().equals(s.name())).toList();
        return named.size() == 1 && named.getFirst().equals(new Slot(req.name(), req.type(), req.binding(), true));
    }
    static long checked, accepted;
    static void compare(Required req, List<Slot> slots) {
        boolean expected = oracle(req, slots);
        if (scan(req, slots) != expected) throw new AssertionError(req + " " + slots);
        checked++;
        if (expected) accepted++;
    }
    static void enumerate(Required req, List<Slot> slots, List<Slot> alphabet, int left) {
        compare(req, slots);
        if (left == 0) return;
        for (Slot s : alphabet) {
            slots.add(s);
            enumerate(req, slots, alphabet, left - 1);
            slots.removeLast();
        }
    }
    static void require(boolean b) { if (!b) throw new AssertionError("directed control"); }
    public static void main(String[] args) {
        List<Slot> alphabet = new ArrayList<>();
        for (String name : List.of("required", "other"))
            for (int type = 0; type < 2; type++)
                for (int binding = 0; binding < 2; binding++)
                    for (boolean init : List.of(false, true))
                        alphabet.add(new Slot(name, type, binding, init));
        for (int type = 0; type < 2; type++)
            for (int binding = 0; binding < 2; binding++)
                enumerate(new Required("required", type, binding), new ArrayList<>(), alphabet, 4);
        require(checked == 279620 && accepted == 9028);
        var r = new Required("required", 0, 0);
        var good = new Slot("required", 0, 0, true);
        var invalid = new Slot("required", 0, 0, false);
        var unrelated = new Slot("other", 0, 0, true);
        var longPrefix = new ArrayList<>(Collections.nCopies(1_048_576, unrelated));
        longPrefix.add(good);
        compare(r, longPrefix);
        require(scan(r, longPrefix));
        longPrefix.add(invalid);
        compare(r, longPrefix);
        require(!scan(r, longPrefix));
        require(!scan(r, List.of(unrelated)));
        require(!scan(r, List.of(invalid)));
        require(!scan(r, List.of(good, invalid)));
        require(!scan(r, List.of(invalid, good)));
        System.out.println("SEALED_FIELD_SCAN_REFERENCE cases=" + checked + " accepted=" + accepted + " rejected=" + (checked - accepted));
    }
}
