package dev.oreslang.compiler.sql;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Trusted, synchronous, bounded materialization; no JDBC resource escapes. */
public final class SqlMaterializedReadV1 {
    private SqlMaterializedReadV1() { }
    @FunctionalInterface
    interface StatementFactory { PreparedStatement prepare() throws SQLException; }

    /** Caller supplies a checked read-only plan and an exclusively owned connection. */
    static List<List<Object>> read(StatementFactory factory, List<SqlRowDecoderV1.Column> columns,
                                   int maxRows, int maxTextUnits) throws SQLException {
        Objects.requireNonNull(factory);
        var shape = List.copyOf(columns);
        if (maxRows < 1 || maxRows > 4096 || maxTextUnits < 0 || maxTextUnits > 1048576
                || shape.isEmpty() || shape.size() > 256)
            throw new IllegalArgumentException("E_SQL_READ_BUDGET");
        var labels = new java.util.HashSet<String>();
        for (var col : shape) if (!labels.add(col.name())) throw new IllegalArgumentException("E_SQL_ROW_SHAPE");
        var rows = new ArrayList<List<Object>>();
        int remaining = maxTextUnits;
        try (var statement = factory.prepare(); var result = statement.executeQuery()) {
            var metadata = result.getMetaData();
            if (metadata.getColumnCount() != shape.size()) throw new SQLException("E_SQL_ROW_SHAPE");
            for (int i = 0; i < shape.size(); i++)
                if (!shape.get(i).name().equals(metadata.getColumnLabel(i + 1))) throw new SQLException("E_SQL_ROW_SHAPE");
            while (result.next()) {
                if (rows.size() == maxRows) throw new SQLException("E_SQL_ROW_BUDGET");
                var row = SqlRowDecoderV1.decode(result, shape);
                for (Object value : row) if (value instanceof String s) {
                    if (s.length() > remaining) throw new SQLException("E_SQL_TEXT_BUDGET");
                    remaining -= s.length();
                }
                rows.add(row);
            }
        }
        // Publication only after the cursor and statement closed successfully.
        return List.copyOf(rows);
    }
}
