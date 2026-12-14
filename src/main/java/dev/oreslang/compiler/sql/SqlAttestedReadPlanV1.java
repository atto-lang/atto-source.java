package dev.oreslang.compiler.sql;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Checked plan binds schema identity internally, never from a separate runtime argument. */
public final class SqlAttestedReadPlanV1 {
    private final List<SqlSchemaIdentityV1.Table> descriptor;
    private final String fingerprint;
    private final SqlCheckedStatementV1 checked;
    private SqlAttestedReadPlanV1(List<SqlSchemaIdentityV1.Table> descriptor, String fingerprint, SqlCheckedStatementV1 checked) {
        this.descriptor = descriptor;
        this.fingerprint = fingerprint;
        this.checked = checked;
    }
    public static SqlAttestedReadPlanV1 check(List<SqlSchemaIdentityV1.Table> schema, String source) {
        var descriptor = List.copyOf(schema);
        var fingerprint = SqlSchemaIdentityV1.fingerprint(descriptor);
        var checker = new SqlQueryCheckerV1(descriptor.stream().map(t -> new SqlQueryCheckerV1.Table(t.name(),
                t.columns().stream().map(c -> new SqlQueryCheckerV1.Column(c.name(),
                        SqlQueryCheckerV1.SqlType.valueOf(c.kind().name()), c.nullable(), c.hasDefault())).toList())).toList());
        var checked = SqlCheckedStatementV1.check(checker, source);
        if (checked.mutates()) throw new IllegalArgumentException("E_SQL_READ_ONLY");
        return new SqlAttestedReadPlanV1(descriptor, fingerprint, checked);
    }
    public String schemaIdentity() { return fingerprint; }
    public List<SqlQueryCheckerV1.ResultColumn> columns() { return checked.columns(); }

    /** Transfer exclusive ownership of a trusted SQLite connection, without performing I/O here. */
    public SqlAsyncOwnedSessionV1 openAsync(Object owner, long generation, java.sql.Connection connection) {
        return SqlAsyncOwnedSessionV1.open(owner, generation, fingerprint, connection);
    }

    /** A trusted dispatcher shares one budget across its admitted sessions. */
    public SqlAsyncOwnedSessionV1 openAsync(Object owner, long generation, java.sql.Connection connection,
                                            SqlAsyncBudgetV1 budget) {
        return SqlAsyncOwnedSessionV1.open(owner, generation, fingerprint, connection, budget);
    }

    /** Trusted dispatcher retains distinct supervisor authority for termination draining. */
    public SqlAsyncOwnedSessionV1 openAsync(Object owner, long generation, java.sql.Connection connection,
                                            SqlAsyncBudgetV1 budget, Object supervisor) {
        return SqlAsyncOwnedSessionV1.open(owner, generation, fingerprint, connection, budget, supervisor);
    }

    /** Submit a schema-bound read. No JDBC method executes on the submitting thread. */
    public SqlAsyncReadGateV1.Ticket submitOwned(SqlAsyncOwnedSessionV1 session, Object owner, long generation,
                                                Map<String, ?> arguments, int maxRows, int maxTextUnits) {
        Objects.requireNonNull(session).authorize(owner, generation, fingerprint);
        if (maxRows < 1 || maxRows > 4096 || maxTextUnits < 0 || maxTextUnits > 1048576)
            throw new IllegalArgumentException("E_SQL_READ_BUDGET");
        var frozen = checked.snapshotArguments(arguments);
        return session.submit(owner, generation, fingerprint, connection ->
                SqlPhysicalSchemaV1.read(connection, descriptor,
                        () -> checked.read(connection, frozen, maxRows, maxTextUnits)));
    }

    /** Trusted dispatcher must transfer an exclusive connection and supply owner authority. */
    public List<List<Object>> readOwned(SqlOwnedReadSessionV1 session, Object owner, long generation,
                                        Map<String, ?> arguments, int maxRows, int maxTextUnits) throws SQLException {
        return Objects.requireNonNull(session).read(owner, generation, fingerprint, connection ->
                SqlPhysicalSchemaV1.read(connection, descriptor,
                        () -> checked.read(connection, arguments, maxRows, maxTextUnits)));
    }
}
