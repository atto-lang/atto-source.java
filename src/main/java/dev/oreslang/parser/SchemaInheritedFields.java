package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.SchemaHeaderResolver.*;
import static dev.oreslang.parser.SchemaFieldContracts.*;

/** Metadata-only composition; not a mutable subtype or executable admission proof. */
public final class SchemaInheritedFields {
    private SchemaInheritedFields() { }
    public record Identified(String id, Field field) { }
    public record Body(Declaration declaration, List<Identified> fields) {
        public Body { fields = List.copyOf(fields); }
    }
    public record Effective(String name, List<Identified> fields, Report contracts,
                            List<String> unverifiedInterfaces, boolean admitted) {
        public Effective {
            fields = List.copyOf(fields);
            unverifiedInterfaces = List.copyOf(unverifiedInterfaces);
        }
    }
    private static IllegalArgumentException fail(String reason) {
        return new IllegalArgumentException("E_SCHEMA_FIELDS: " + reason);
    }
    private static final Resolved EMPTY = new Resolved("validation", List.of(), List.of(), List.of());
    private static final Resolved INHERITED = new Resolved("validation", List.of(), List.of(), List.of("inherited_field"));
    private static String id(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_]{0,63}")) throw fail("invalid identity");
        return value;
    }
    public static Map<String, Effective> compose(List<Body> bodies, List<NamedObligation> obligations, List<Contract> catalog) {
        if (bodies == null || bodies.size() > 128) throw fail("catalog budget");
        verify(EMPTY, List.of(), catalog);
        var local = new TreeMap<String, Map<String, Identified>>();
        var declarations = new ArrayList<Declaration>();
        for (Body body : bodies) {
            if (body == null || body.declaration() == null || body.declaration().header() == null || body.fields().size() > 256) throw fail("invalid body");
            var own = new TreeMap<String, Identified>();
            for (Identified item : body.fields()) {
                if (item == null || item.field() == null || own.putIfAbsent(id(item.id()), item) != null) throw fail("duplicate or invalid identity");
            }
            verify(EMPTY, own.values().stream().map(Identified::field).toList(), List.of());
            if (local.putIfAbsent(body.declaration().header().name(), own) != null) throw fail("duplicate declaration");
            declarations.add(body.declaration());
        }
        var resolved = resolve(declarations, obligations);
        var order = new ArrayList<>(resolved.values());
        order.sort(Comparator.comparingInt(r -> r.ancestors().size()));
        var result = new TreeMap<String, Effective>();
        for (Resolved r : order) {
            Effective parent = r.ancestors().isEmpty() ? null : result.get(r.ancestors().getFirst());
            var fields = new TreeMap<String, Identified>();
            var names = new HashMap<String, String>();
            if (parent != null) for (Identified item : parent.fields()) {
                fields.put(item.id(), item);
                names.put(item.field().name(), item.id());
            }
            for (Identified item : local.get(r.name()).values()) {
                var f = item.field();
                var old = fields.get(item.id());
                String existing = names.get(f.name());
                if (existing != null && !existing.equals(item.id())) throw fail("inherited name collision");
                if (old != null) {
                    if (!old.field().name().equals(f.name()) || old.field().type() != f.type()) throw fail("inherited identity changed");
                    if (!verify(INHERITED, List.of(f), List.of(new Contract("inherited_field", List.of(old.field())))).admitted()) throw fail("inherited constraint weakened");
                }
                fields.put(item.id(), item);
                names.put(f.name(), item.id());
            }
            if (fields.size() > 256) throw fail("effective field budget");
            var report = verify(r, fields.values().stream().map(Identified::field).toList(), catalog);
            result.put(r.name(), new Effective(r.name(), List.copyOf(fields.values()), report, r.interfaces(),
                    report.admitted() && r.interfaces().isEmpty() && (parent == null || parent.admitted())));
        }
        return Collections.unmodifiableMap(result);
    }
}
