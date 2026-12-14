package dev.oreslang.compiler.sql;

import java.util.ArrayList;
import java.util.List;

/** Compiler-owned placeholders. Never accepts runtime values or expression text. */
final class SqlPipeParameterPlanV1 {
    static final int MAX_SQL_CHARS = 16 * 1024;
    record Marker(String name, int offset) { }
    record Plan(String sql, List<Marker> markers) {
        Plan { markers = List.copyOf(markers); }
        void verifyTokens(List<Marker> actual) {
            if (!markers.equals(actual)) throw invalid();
        }
        void verifyBindingOrder(List<String> names) {
            if (!markers.stream().map(Marker::name).toList().equals(names)) throw invalid();
        }
    }
    private SqlPipeParameterPlanV1() { }
    static Plan build(List<String> text) {
        if (text == null || text.size() < 2 || text.size() > 1025) throw invalid();
        var fragments = List.copyOf(text);
        var markers = new ArrayList<Marker>();
        var sql = new StringBuilder();
        for (int i = 0; i < fragments.size(); i++) {
            if (i != 0) {
                String name = "atto_pipe_hole_" + (i - 1);
                markers.add(new Marker(name, sql.length()));
                append(sql, ":" + name);
            }
            append(sql, fragments.get(i));
        }
        return new Plan(sql.toString(), markers);
    }
    private static void append(StringBuilder sql, String text) {
        if (text.length() > MAX_SQL_CHARS - sql.length()) throw invalid();
        sql.append(text);
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("E_SQL_PIPE_PARAMETER_PROVENANCE: invalid hole count, size, marker origin or binding order");
    }
}
