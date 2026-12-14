package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Trusted compiler/host bridge for already evaluated typed holes, not guest authority. */
public final class SqlCheckedPipeStatementV1 {
    private final SqlCheckedStatementV1 statement;
    private final List<SqlQueryCheckerV1.Param> parameters;

    SqlCheckedPipeStatementV1(SqlCheckedStatementV1 statement, List<SqlQueryCheckerV1.Param> parameters) {
        this.statement = Objects.requireNonNull(statement);
        this.parameters = List.copyOf(parameters);
        if (this.parameters.isEmpty() || this.parameters.size() != statement.parameterCount())
            throw new IllegalArgumentException("E_SQL_PIPE_PARAMETER_PROVENANCE");
        for (int i = 0; i < this.parameters.size(); i++) {
            if (!this.parameters.get(i).name().equals("atto_pipe_hole_" + i))
                throw new IllegalArgumentException("E_SQL_PIPE_PARAMETER_PROVENANCE");
        }
    }

    public int parameterCount() { return parameters.size(); }
    public boolean mutates() { return statement.mutates(); }
    public List<SqlQueryCheckerV1.ResultColumn> columns() { return statement.columns(); }

    // Owner-confined list: each position corresponds to one evaluated hole,
    // including repeated source expressions. Never interpolate runtime text.
    private Map<String, ?> freeze(List<?> values) {
        Objects.requireNonNull(values);
        if (values.size() != parameters.size())
            throw new IllegalArgumentException("E_SQL_BIND_NAMES");
        var arguments = new LinkedHashMap<String, Object>();
        for (int i = 0; i < parameters.size(); i++) {
            arguments.put(parameters.get(i).name(), values.get(i));
        }
        return statement.snapshotArguments(arguments);
    }

    public PreparedStatement prepare(Connection connection, List<?> values) throws SQLException {
        return statement.prepare(connection, freeze(values));
    }

    public List<List<Object>> read(Connection connection, List<?> values, int maxRows, int maxTextUnits) throws SQLException {
        return statement.read(connection, freeze(values), maxRows, maxTextUnits);
    }

    public List<List<Object>> readOwned(SqlOwnedReadSessionV1 session, Object owner, long generation,
                                        String planSchema, List<?> values, int maxRows, int maxTextUnits) throws SQLException {
        return statement.readOwned(session, owner, generation, planSchema, freeze(values), maxRows, maxTextUnits);
    }
}
