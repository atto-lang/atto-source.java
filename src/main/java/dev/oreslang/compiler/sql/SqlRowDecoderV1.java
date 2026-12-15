package dev.oreslang.compiler.sql;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Trusted SQLite JDBC reference decoder; does not own the cursor or execute SQL. */
public final class SqlRowDecoderV1 {
    public record Column(String name, SqlBindingPlanV1.Kind kind, boolean nullable) {
        public Column { if (name == null || name.isEmpty()) throw new IllegalArgumentException("E_SQL_ROW_NAME"); Objects.requireNonNull(kind); }
    }
    private SqlRowDecoderV1() { }
    /** One positioned row, exact labels and count, no coercion from strings or blobs. */
    public static List<Object> decode(ResultSet row, List<Column> columns) throws SQLException {
        Objects.requireNonNull(row);
        var expected = List.copyOf(columns);
        if (expected.isEmpty() || expected.size() > 256) throw new SQLException("E_SQL_ROW_BUDGET");
        var metadata = row.getMetaData();
        if (metadata.getColumnCount() != expected.size()) throw new SQLException("E_SQL_ROW_SHAPE");
        var names = new HashSet<String>();
        for (int i = 0; i < expected.size(); i++) {
            String name = expected.get(i).name();
            if (!names.add(name) || !name.equals(metadata.getColumnLabel(i + 1))) throw new SQLException("E_SQL_ROW_SHAPE");
        }
        var values = new ArrayList<Object>(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            Column c = expected.get(i);
            Object v = row.getObject(i + 1);
            if (v == null) {
                if (!c.nullable()) throw new SQLException("E_SQL_ROW_NULL: " + c.name());
                values.add(null); continue;
            }
            Object normalized = switch (c.kind()) {
                case INT -> v instanceof Integer n ? n.longValue() : v instanceof Long n ? n : null;
                case TEXT -> v instanceof String s ? s : null;
                case BOOL -> v instanceof Integer n && (n == 0 || n == 1) ? n == 1
                        : v instanceof Long n && (n == 0L || n == 1L) ? n == 1L : null;
                case FLOAT -> v instanceof Double d && Double.isFinite(d) ? d : null;
            };
            if (normalized == null) throw new SQLException("E_SQL_ROW_TYPE: " + c.name());
            values.add(normalized);
        }
        return Collections.unmodifiableList(values);
    }
}
