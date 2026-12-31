package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.parser.SchemaFieldContracts.*;
import static dev.oreslang.parser.SchemaHeaderResolver.*;

public final class SchemaFieldContractsTest {
    private static int checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError("check " + checks);
        checks++;
    }
    private static void reject(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException expected) { check(true); return; }
        throw new AssertionError("invalid input accepted");
    }
    private static Field field(boolean required, boolean nullable, Interval interval) {
        return new Field("age", Scalar.I64, required, nullable, interval);
    }
    private static Resolved obligations(String... names) {
        return new Resolved("child", List.of(), List.of(), List.of(names));
    }
    private static List<Field> fields(Field f) { return f == null ? List.of() : List.of(f); }
    private static boolean accepts(Field field, int value, boolean open) {
        // 0=absent, 1=null, other representatives are integers -3 through 3.
        if (field == null) return open || value == 0;
        if (value == 0) return !field.required();
        if (value == 1) return field.nullable();
        int number = value - 5;
        return number >= field.interval().min() && number <= field.interval().max();
    }
    public static void main(String[] args) {
        var base = new Declaration(new SchemaHeader("base", false, null, List.of(), List.of("age_contract")), false);
        var child = new Declaration(new SchemaHeader("child", false, "base", List.of(), List.of("other")), false);
        var resolved = resolve(List.of(child, base), List.of(new NamedObligation("age_contract", Kind.CONTRACT), new NamedObligation("other", Kind.CONTRACT))).get("child");
        check(resolved.contracts().equals(List.of("age_contract", "other")));
        var narrow = field(true, false, new Interval(0, 10));
        var broad = field(true, false, new Interval(-1, 20));
        var good = new Contract("age_contract", List.of(broad));
        check(verify(resolved, List.of(narrow), List.of(good, new Contract("other", List.of()))).admitted());
        var unknown = verify(resolved, List.of(narrow), List.of(good));
        check(!unknown.admitted() && unknown.results().getLast().status() == Status.UNKNOWN);
        check(!verify(resolved, List.of(narrow), List.of(good, new Contract("other", List.of(field(true, false, new Interval(0, 0)))))).admitted());
        check(!verify(obligations("age_contract"), List.of(field(true, false, null)), List.of(good)).admitted());
        check(!verify(obligations("age_contract"), List.of(new Field("age", Scalar.STRING, true, false, null)), List.of(good)).admitted());
        check(Interval.decimal("-9223372036854775808", "9223372036854775807").equals(new Interval(Long.MIN_VALUE, Long.MAX_VALUE)));
        for (String bad : List.of("-0", "01", "+1", "9223372036854775808", "-9223372036854775809")) reject(() -> Interval.decimal(bad, "1"));
        reject(() -> new Interval(1, 0));
        reject(() -> verify(obligations("age_contract"), List.of(narrow, narrow), List.of(good)));
        reject(() -> verify(obligations("age_contract"), List.of(narrow), List.of(good, good)));
        reject(() -> verify(obligations("age_contract", "age_contract"), List.of(narrow), List.of(good)));
        reject(() -> verify(obligations("age_contract"), List.of(new Field("age", Scalar.BOOL, true, false, new Interval(0, 1))), List.of(good)));
        var profiles = new ArrayList<Field>(); profiles.add(null);
        for (int a = -2; a <= 2; a++) for (int b = a; b <= 2; b++)
            for (boolean required : new boolean[]{false, true}) for (boolean nullable : new boolean[]{false, true})
                profiles.add(field(required, nullable, new Interval(a, b)));
        int pairs = 0, comparisons = 0;
        for (Field w : profiles) for (Field r : profiles) {
            boolean expected = true;
            for (int v = 0; v < 9; v++) {
                comparisons++;
                if (accepts(w, v, false) && !accepts(r, v, true)) { expected = false; break; }
            }
            check(verify(obligations("age_contract"), fields(w), List.of(new Contract("age_contract", fields(r)))).admitted() == expected);
            pairs++;
        }
        check(pairs == 3721 && comparisons == 16545);
        System.out.println(checks + " checks; " + pairs + " ordered pairs; " + comparisons + " membership comparisons");
    }
}
