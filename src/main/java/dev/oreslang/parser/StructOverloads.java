package dev.oreslang.parser;

import java.util.*;

/**
 * Index for a single nominal owner/member family. An omitted slot has
 * no type and still counts towards width. A supplied None matches scalar
 * Option slots only. The order of declaration never breaks a tie.
 */
final class StructOverloads<T> {
    record Slot(String name, String type, boolean optional) {}
    record Match<T>(T target, String code, String reason) {}
    private static final class Column {
        final BitSet present = new BitSet();
        final BitSet required = new BitSet();
        final BitSet options = new BitSet();
        final Map<String, BitSet> typed = new HashMap<>();
        String label;
        boolean mixed;
    }
    private final List<Column> columns = new ArrayList<>();
    private final Map<String,Integer> positions = new HashMap<>();
    private final Map<List<String>,T> exact = new HashMap<>();
    private final Map<Integer,BitSet> lengths = new HashMap<>();
    private final List<T> entries = new ArrayList<>();
    private final List<List<Slot>> signatures = new ArrayList<>();

    boolean add(List<Slot> slots, T member) {
        Objects.requireNonNull(member);
        var signature = slots.stream().map(Slot::type).toList();
        if (exact.putIfAbsent(signature, member) != null) return false;
        int id = entries.size();
        entries.add(member);
        signatures.add(List.copyOf(slots));
        lengths.computeIfAbsent(slots.size(), k -> new BitSet()).set(id);
        for (int i = 0; i < slots.size(); i++) {
            if (i == columns.size()) columns.add(new Column());
            var c = columns.get(i);
            var f = slots.get(i);
            if (c.label == null) c.label = f.name;
            else if (!c.label.equals(f.name)) c.mixed = true;
            positions.merge(f.name, i, (a,b) -> a.equals(b) ? a : -2);
            c.present.set(id);
            if (!f.optional) c.required.set(id);
            if (f.type.endsWith("?")) c.options.set(id);
            c.typed.computeIfAbsent(f.type, k -> new BitSet()).set(id);
        }
        return true;
    }

    List<T> values() { return Collections.unmodifiableList(entries); }

    int position(String label) {
        int i = positions.getOrDefault(label, -1);
        return i >= 0 && columns.get(i).mixed ? -2 : i;
    }

    private String describe(int id) {
        var description = new StringJoiner(", ", "(", ")");
        for (var slot : signatures.get(id))
            description.add(slot.type + " " + slot.name + (slot.optional ? "?" : ""));
        return description.toString();
    }

    Match<T> select(List<String> types) {
        int width = types.size();
        if (width > columns.size()) return new Match<>(null,"E_ARITY","argument past last slot");
        boolean complete = true;
        for (String type : types) if (type == null) complete = false;
        if (complete) {
            T hit = exact.get(types);
            if (hit != null) return new Match<>(hit,null,null);
        }
        BitSet candidates = new BitSet();
        if (width == 0) candidates.set(0,entries.size());
        else candidates.or(columns.get(width - 1).present);
        // Classify missing arguments before type mismatches, even on a miss.
        for (int i = 0; i < columns.size(); i++)
            if (i >= width || types.get(i) == null) candidates.andNot(columns.get(i).required);
        if (candidates.isEmpty()) return new Match<>(null,"E_ARITY","missing required argument");
        for (int i = 0; i < width; i++) {
            String type = types.get(i);
            if (type == null) continue;
            var column = columns.get(i);
            var mask = type.equals("None") ? column.options : column.typed.get(type);
            if (mask == null) candidates.clear();
            else candidates.and(mask);
            if (candidates.isEmpty()) return new Match<>(null,"E_TYPE","incompatible type at slot " + (i+1));
        }
        var full = lengths.get(width);
        if (complete && full != null && candidates.intersects(full)) candidates.and(full);
        int winner = candidates.nextSetBit(0);
        int second = candidates.nextSetBit(winner + 1);
        if (second >= 0) return new Match<>(null, "E_AMBIGUOUS",
                "ambiguous overload between " + describe(winner) + " and " + describe(second)
                        + ". Supply a distinguishing argument");
        return new Match<>(entries.get(winner),null,null);
    }
}
