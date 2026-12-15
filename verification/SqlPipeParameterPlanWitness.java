package dev.oreslang.compiler.sql;

import java.util.ArrayList;
import java.util.List;

/** Bounded executable provenance model, not SQL parser or JDBC execution. */
public final class SqlPipeParameterPlanWitness {
    private static int checked;
    private static void require(boolean ok) { if (!ok) throw new AssertionError("case " + checked); }
    private static void reject(Runnable test) {
        try { test.run(); }
        catch (IllegalArgumentException expected) { checked++; return; }
        throw new AssertionError("accepted invalid provenance");
    }
    public static void main(String[] args) {
        String[] parts = {"", "a", "'", ":", "?", "é😀", "atto_pipe_hole_0", "--", "\n", "/*"};
        for (String a : parts) for (String b : parts) for (String c : parts) {
            var plan = SqlPipeParameterPlanV1.build(List.of(a, b, c));
            var m = plan.markers();
            require(plan.sql().equals(a + ":atto_pipe_hole_0" + b + ":atto_pipe_hole_1" + c));
            require(m.size() == 2 && m.get(0).offset() == a.length()
                    && m.get(1).offset() == a.length() + ":atto_pipe_hole_0".length() + b.length());
            plan.verifyTokens(m);
            plan.verifyBindingOrder(List.of(m.get(0).name(), m.get(1).name()));
            checked++;
            reject(() -> plan.verifyTokens(List.of(m.get(1), m.get(0))));
            reject(() -> plan.verifyTokens(List.of(m.get(0))));
            reject(() -> plan.verifyTokens(List.of(new SqlPipeParameterPlanV1.Marker(m.get(0).name(), m.get(0).offset()+1), m.get(1))));
            reject(() -> plan.verifyBindingOrder(List.of(m.get(1).name(), m.get(0).name())));
        }
        var max = new ArrayList<String>();
        for (int i = 0; i < 1026; i++) max.add("");
        reject(() -> SqlPipeParameterPlanV1.build(max));
        reject(() -> SqlPipeParameterPlanV1.build(List.of("x".repeat(16384), "")));
        reject(() -> SqlPipeParameterPlanV1.build(List.of("static")));
        require(checked == 5003);
        System.out.println("PASS " + checked + " parameter provenance cases");
    }
}
