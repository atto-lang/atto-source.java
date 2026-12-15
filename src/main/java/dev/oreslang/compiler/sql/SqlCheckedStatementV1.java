package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Trusted compiler/host bridge; not a guest capability or a general source parser. */
public final class SqlCheckedStatementV1 {
    private final SqlQueryCheckerV1.CheckedQuery query;
    private final List<SqlBindingPlanV1.Parameter> positions;
    private SqlCheckedStatementV1(SqlQueryCheckerV1.CheckedQuery query) {
        this.query = query;
        this.positions = query.params().stream().map(p -> new SqlBindingPlanV1.Parameter(
                p.name(), SqlBindingPlanV1.Kind.valueOf(p.type().name()), p.nullable())).toList();
    }

    /** Source SQL is a trusted compile-time input, not a runtime string from a guest. */
    public static SqlCheckedStatementV1 check(SqlQueryCheckerV1 checker, String source) {
        return new SqlCheckedStatementV1(Objects.requireNonNull(checker).check(source));
    }
    /**
     * Compile-time fragments only. The checker attests every synthesized marker
     * and its positional origin before any runtime value can reach JDBC.
     */
    public static SqlCheckedPipeStatementV1 checkPipeParts(SqlQueryCheckerV1 checker, List<String> text) {
        var checked = Objects.requireNonNull(checker).checkPipeParts(text);
        return new SqlCheckedPipeStatementV1(new SqlCheckedStatementV1(checked), checked.params());
    }

    public boolean mutates() { return query.mutates(); }
    public List<SqlQueryCheckerV1.ResultColumn> columns() { return List.copyOf(query.columns()); }
    public int parameterCount() { return positions.size(); }

    /** Freeze validated scalar arguments before crossing the worker boundary. */
    Map<String, ?> snapshotArguments(Map<String, ?> arguments) {
        Objects.requireNonNull(arguments);
        if (arguments.size() > 4096) throw new IllegalArgumentException("E_SQL_BIND_BUDGET");
        var copy = new java.util.LinkedHashMap<>(arguments);
        SqlBindingPlanV1.of(positions, copy);
        int remaining = 1048576;
        for (var value : copy.values()) if (value instanceof String text) {
            if (text.length() > remaining) throw new IllegalArgumentException("E_SQL_BIND_TEXT_BUDGET");
            remaining -= text.length();
        }
        return java.util.Collections.unmodifiableMap(copy);
    }

    /** Bounded read-only materialization; the caller still owns the connection and authority. */
    public List<List<Object>> read(Connection connection, Map<String, ?> arguments,
                                   int maxRows, int maxTextUnits) throws SQLException {
        if (mutates()) throw new IllegalArgumentException("E_SQL_READ_ONLY");
        var shape = columns().stream().map(c -> new SqlRowDecoderV1.Column(
                c.name(), SqlBindingPlanV1.Kind.valueOf(c.type().name()), c.nullable())).toList();
        return SqlMaterializedReadV1.read(() -> prepare(connection, arguments), shape, maxRows, maxTextUnits);
    }

    /** Trusted descriptor identity and owner token originate in the dispatcher, not guest input. */
    public List<List<Object>> readOwned(SqlOwnedReadSessionV1 session, Object owner, long generation,
                                        String planSchema, Map<String, ?> arguments,
                                        int maxRows, int maxTextUnits) throws SQLException {
        if (mutates()) throw new IllegalArgumentException("E_SQL_READ_ONLY");
        return Objects.requireNonNull(session).read(owner, generation, planSchema,
                connection -> read(connection, arguments, maxRows, maxTextUnits));
    }

    /** The trusted owner supplies the connection and enforces authority, transaction and lifetime. */
    public PreparedStatement prepare(Connection connection, Map<String, ?> arguments) throws SQLException {
        var plan = SqlBindingPlanV1.of(positions, snapshotArguments(arguments));
        PreparedStatement statement = Objects.requireNonNull(connection).prepareStatement(query.sql());
        try {
            plan.bind(statement);
            return statement;
        } catch (SQLException | RuntimeException | Error failure) {
            try { statement.close(); }
            catch (SQLException | RuntimeException | Error closeFailure) {
                // A driver may reuse the same throwable for bind and close.
                // Self-suppression would mask the original binding failure.
                if (closeFailure != failure) failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }
}
