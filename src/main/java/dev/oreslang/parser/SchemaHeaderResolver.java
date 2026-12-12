package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** File-local metadata resolution only. Resolved names are obligations, not proofs. */
public final class SchemaHeaderResolver {
    private SchemaHeaderResolver() { }
    public enum Kind { INTERFACE, TRAIT, CONTRACT }
    public record Declaration(SchemaHeader header, boolean sealed) { }
    public record NamedObligation(String name, Kind kind) { }
    public record Resolved(String name, List<String> ancestors,
                           List<String> interfaces, List<String> contracts) {
        public Resolved {
            ancestors = List.copyOf(ancestors);
            interfaces = List.copyOf(interfaces);
            contracts = List.copyOf(contracts);
        }
    }

    private static IllegalArgumentException fail(String reason) {
        return new IllegalArgumentException("E_SCHEMA_RESOLUTION: " + reason);
    }
    private static String name(String value) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"))
            throw fail("invalid name");
        return value;
    }
    private static void checkList(List<String> names) {
        if (names.size() > 128) throw fail("obligation budget");
        var seen = new HashSet<String>();
        for (String n : names) if (!seen.add(name(n))) throw fail("duplicate obligation");
    }

    /** All declarations are validated, including otherwise unreachable schemas. */
    public static Map<String, Resolved> resolve(List<Declaration> declarations,
                                               List<NamedObligation> obligations) {
        if (declarations == null || obligations == null || declarations.size() > 128 || obligations.size() > 256)
            throw fail("catalog budget");
        var schemas = new TreeMap<String, Declaration>();
        var kinds = new TreeMap<String, Kind>();
        for (NamedObligation o : obligations) {
            if (o == null || o.kind() == null || kinds.putIfAbsent(name(o.name()), o.kind()) != null)
                throw fail("duplicate or invalid obligation declaration");
        }
        for (Declaration d : declarations) {
            if (d == null || d.header() == null) throw fail("invalid schema declaration");
            SchemaHeader h = d.header();
            String n = name(h.name());
            if (kinds.containsKey(n) || schemas.putIfAbsent(n, d) != null) throw fail("duplicate declaration");
            checkList(h.interfaces());
            checkList(h.contracts());
            if (h.base() != null) name(h.base());
        }
        for (Declaration d : schemas.values()) {
            SchemaHeader h = d.header();
            if (h.base() != null) {
                Declaration b = schemas.get(h.base());
                if (b == null) throw fail("unknown or wrong-kind base");
                if (b.sealed()) throw fail("sealed base");
            }
            for (String n : h.interfaces()) {
                Kind k = kinds.get(n);
                if (k != Kind.INTERFACE && k != Kind.TRAIT) throw fail("unknown or wrong-kind interface");
            }
            for (String n : h.contracts()) if (kinds.get(n) != Kind.CONTRACT) throw fail("unknown or wrong-kind contract");
        }
        var resolved = new TreeMap<String, Resolved>();
        for (String start : schemas.keySet()) {
            if (resolved.containsKey(start)) continue;
            var path = new ArrayList<String>();
            Set<String> visiting = new HashSet<>();
            String n = start;
            while (n != null && !resolved.containsKey(n)) {
                if (!visiting.add(n)) throw fail("inheritance cycle");
                path.add(n);
                n = schemas.get(n).header().base();
            }
            for (int i = path.size() - 1; i >= 0; i--) {
                String key = path.get(i);
                SchemaHeader h = schemas.get(key).header();
                var ancestors = new ArrayList<String>();
                var interfaces = new TreeSet<>(h.interfaces());
                var contracts = new TreeSet<>(h.contracts());
                if (h.base() != null) {
                    Resolved parent = resolved.get(h.base());
                    ancestors.add(h.base());
                    ancestors.addAll(parent.ancestors());
                    interfaces.addAll(parent.interfaces());
                    contracts.addAll(parent.contracts());
                }
                resolved.put(key, new Resolved(key, ancestors, List.copyOf(interfaces), List.copyOf(contracts)));
            }
        }
        return java.util.Collections.unmodifiableMap(resolved);
    }
}
