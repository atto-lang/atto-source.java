package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Pure metadata entailment; never a runtime validator or executable admission gate. */
public final class SchemaFieldContracts {
    private SchemaFieldContracts() { }
    public enum Scalar { BOOL, I64, STRING, BYTES }
    public enum Status { PROVEN, DISPROVEN, UNKNOWN }
    public record Interval(long min, long max) {
        public Interval {
            if (min > max) throw new IllegalArgumentException("empty interval");
        }
        public static Interval decimal(String min, String max) {
            return new Interval(bound(min), bound(max));
        }
        private static long bound(String text) {
            if (text == null || text.length() > 20 || !text.matches("0|-?[1-9][0-9]*"))
                throw new IllegalArgumentException("noncanonical bound");
            return Long.parseLong(text);
        }
    }
    public record Field(String name, Scalar type, boolean required, boolean nullable, Interval interval) { }
    public record Contract(String name, List<Field> fields) {
        public Contract { fields = List.copyOf(fields); }
    }
    public record Issue(String field, String reason) { }
    public record Result(String name, Status status, List<Issue> issues) {
        public Result { issues = List.copyOf(issues); }
    }
    public record Report(boolean admitted, List<Result> results) {
        public Report { results = List.copyOf(results); }
    }
    private static String name(String n) {
        if (n == null || !n.matches("[a-z][a-z0-9_]{0,63}")) throw new IllegalArgumentException("invalid field/contract name");
        return n;
    }
    private static Map<String, Field> fields(List<Field> input) {
        if (input == null || input.size() > 256) throw new IllegalArgumentException("field budget");
        Map<String, Field> out = new TreeMap<>();
        for (Field f : input) {
            if (f == null || f.type() == null || (f.interval() != null && f.type() != Scalar.I64)
                    || out.putIfAbsent(name(f.name()), f) != null) throw new IllegalArgumentException("invalid field");
        }
        return out;
    }
    /** Required names come from the existing header resolver, not a separate subset argument. */
    public static Report verify(SchemaHeaderResolver.Resolved resolved, List<Field> writer, List<Contract> catalog) {
        if (resolved == null || catalog == null || catalog.size() > 128 || resolved.contracts().size() > 128)
            throw new IllegalArgumentException("contract budget");
        var actual = fields(writer);
        var required = new TreeSet<String>();
        for (String n : resolved.contracts()) if (!required.add(name(n))) throw new IllegalArgumentException("duplicate obligation");
        Map<String, Map<String, Field>> contracts = new TreeMap<>();
        for (Contract c : catalog) {
            if (c == null || contracts.putIfAbsent(name(c.name()), fields(c.fields())) != null)
                throw new IllegalArgumentException("duplicate or invalid contract");
        }
        List<Result> results = new ArrayList<>();
        boolean admitted = true;
        for (String n : required) {
            var contract = contracts.get(n);
            if (contract == null) {
                results.add(new Result(n, Status.UNKNOWN, List.of(new Issue(null, "missing_contract"))));
                admitted = false;
                continue;
            }
            var issues = new ArrayList<Issue>();
            for (Field r : contract.values()) {
                Field f = actual.get(r.name());
                if (f == null) {
                    if (r.required()) issues.add(new Issue(r.name(), "missing_field"));
                    continue;
                }
                if (r.required() && !f.required()) issues.add(new Issue(r.name(), "field_may_be_absent"));
                if (!r.nullable() && f.nullable()) issues.add(new Issue(r.name(), "field_may_be_null"));
                if (r.type() != f.type()) issues.add(new Issue(r.name(), "type_mismatch"));
                else if (r.interval() != null) {
                    var interval = f.interval() == null ? new Interval(Long.MIN_VALUE, Long.MAX_VALUE) : f.interval();
                    if (interval.min() < r.interval().min() || interval.max() > r.interval().max())
                        issues.add(new Issue(r.name(), "range_not_contained"));
                }
            }
            results.add(new Result(n, issues.isEmpty() ? Status.PROVEN : Status.DISPROVEN, issues));
            admitted &= issues.isEmpty();
        }
        return new Report(admitted, results);
    }
}
