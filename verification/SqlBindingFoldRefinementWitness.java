package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded production refinement witness against an independent per-position oracle. */
public final class SqlBindingFoldRefinementWitness {
    private record Slot(String name, SqlBindingPlanV1.Kind kind, boolean nullable) {}
    private enum Value { ABSENT, NULL, INT, TEXT, WRONG }
    private record Write(String method, int position, Object value) {}
    private static long checked, accepted, rejected, repeated, zero, nullable;
    private static final List<Slot> DESCRIPTORS = new ArrayList<>();
    private static final List<Write> actual = new ArrayList<>();
    private static final PreparedStatement PROBE = (PreparedStatement) Proxy.newProxyInstance(
        SqlBindingFoldRefinementWitness.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
        (object, method, args) -> {
            switch (method.getName()) {
                case "setLong", "setString", "setNull" -> {
                    actual.add(new Write(method.getName(), (Integer) args[0], args[1]));
                    return null;
                }
                default -> throw new AssertionError("unexpected driver interaction: " + method.getName());
            }
        });
    private static void require(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    private static Object javaValue(Value v) {
        return switch(v) { case NULL -> null; case INT -> 7L; case TEXT -> "x' ? --"; case WRONG -> Boolean.TRUE; case ABSENT -> throw new AssertionError(); };
    }
    private static Value valueOf(String name, Value a, Value b) { return name.equals("a") ? a : b; }
    // Independent rule: for each position check all same-name positions,
    // then compare actual emitted driver setter calls against ordered slots.
    private static List<Write> oracle(List<Slot> slots, Value a, Value b, boolean extra) {
        if (extra) return null;
        for (String name : List.of("a", "b")) {
            var uses = slots.stream().filter(s -> s.name().equals(name)).toList();
            Value value = valueOf(name,a,b);
            if (uses.isEmpty()) { if (value != Value.ABSENT) return null; continue; }
            for (Slot s : uses) {
                if (s.kind() != uses.getFirst().kind()) return null;
                if (value != (s.kind() == SqlBindingPlanV1.Kind.INT ? Value.INT : Value.TEXT)
                        && !(value == Value.NULL && s.nullable())) return null;
            }
        }
        var writes = new ArrayList<Write>();
        int index = 0;
        for (Slot s : slots) {
            Value v = valueOf(s.name(),a,b);
            if (v == Value.NULL)
                writes.add(new Write("setNull",++index,s.kind() == SqlBindingPlanV1.Kind.INT ? Types.BIGINT : Types.VARCHAR));
            else writes.add(new Write(s.kind() == SqlBindingPlanV1.Kind.INT ? "setLong" : "setString",++index,javaValue(v)));
        }
        return writes;
    }
    private static void visit(List<Slot> slots, int remaining) throws SQLException {
        var positions = slots.stream().map(s -> new SqlBindingPlanV1.Parameter(s.name(),s.kind(),s.nullable())).toList();
        for (Value a : Value.values()) for (Value b : Value.values()) for (boolean extra : new boolean[]{false,true}) {
            Map<String,Object> args = new LinkedHashMap<>();
            if (b != Value.ABSENT) args.put("b",javaValue(b)); // reversed input map order on purpose
            if (a != Value.ABSENT) args.put("a",javaValue(a));
            if (extra) args.put("extra",7L);
            var expected = oracle(slots,a,b,extra);
            actual.clear();
            SqlBindingPlanV1 plan;
            try { plan = SqlBindingPlanV1.of(positions,args); }
            catch (IllegalArgumentException denial) {
                require(expected == null,"unexpected rejection: " + slots + " " + a + " " + b);
                require(actual.isEmpty(),"denial produced driver interaction");
                rejected++; checked++; continue;
            }
            require(expected != null,"unexpected admission: " + slots + " " + a + " " + b);
            require(plan.size() == slots.size(),"lost repeated positions");
            plan.bind(PROBE);
            require(expected.equals(actual),"binding order or value disagreement");
            accepted++; checked++;
            if (slots.isEmpty()) zero++;
            if (slots.stream().map(Slot::name).distinct().count() < slots.size()) repeated++;
            if (expected.stream().anyMatch(w -> w.method().equals("setNull"))) nullable++;
        }
        if (remaining > 0) for (Slot s : DESCRIPTORS) {
            var next = new ArrayList<>(slots); next.add(s); visit(next,remaining-1);
        }
    }
    public static void main(String[] args) throws SQLException {
        for (String name : List.of("a","b")) for (var kind : List.of(SqlBindingPlanV1.Kind.INT,SqlBindingPlanV1.Kind.TEXT))
            for (boolean n : new boolean[]{false,true}) DESCRIPTORS.add(new Slot(name,kind,n));
        visit(List.of(),4);
        require(checked==234050 && accepted==2033 && rejected==232017 && repeated==1948 && zero==1 && nullable==792,
            "non-vacuity/model transcript mismatch");
        System.out.printf("SQL_BINDING_PRODUCTION_REFINEMENT_PASS checked=%d accepted=%d rejected=%d repeated=%d zero=%d nullable=%d%n",
            checked,accepted,rejected,repeated,zero,nullable);
    }
}
