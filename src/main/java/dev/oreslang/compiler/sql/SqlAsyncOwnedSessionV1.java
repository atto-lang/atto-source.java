package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.util.List;
import java.util.Objects;

/** Host-only composition of one owned connection and its asynchronous gate. */
public final class SqlAsyncOwnedSessionV1 {
    private final Object owner;
    private final long generation;
    private final String schema;
    private final SqlOwnedReadSessionV1 session;
    private final SqlAsyncReadGateV1 gate;

    private SqlAsyncOwnedSessionV1(Object owner, long generation, String schema, Connection connection, SqlAsyncBudgetV1 budget) {
        Objects.requireNonNull(budget);
        this.owner = owner;
        this.generation = generation;
        this.schema = schema;
        this.session = SqlOwnedReadSessionV1.open(owner, generation, schema, schema, connection);
        this.gate = new SqlAsyncReadGateV1(owner, generation, budget);
    }
    static SqlAsyncOwnedSessionV1 open(Object owner, long generation, String schema, Connection connection) {
        return open(owner, generation, schema, connection, new SqlAsyncBudgetV1(1, 1));
    }
    static SqlAsyncOwnedSessionV1 open(Object owner, long generation, String schema, Connection connection, SqlAsyncBudgetV1 budget) {
        return new SqlAsyncOwnedSessionV1(owner, generation, schema, connection, budget);
    }
    void authorize(Object token, long epoch, String fingerprint) {
        if (token != owner || epoch != generation || !schema.equals(fingerprint))
            throw new IllegalArgumentException("E_SQL_ASYNC_OWNER_OR_SCHEMA");
    }
    SqlAsyncReadGateV1.Ticket submit(Object token, long epoch, String fingerprint, SqlOwnedReadSessionV1.ReadWork work) {
        authorize(token, epoch, fingerprint);
        Objects.requireNonNull(work);
        return gate.submit(token, epoch, () -> session.read(token, epoch, fingerprint, work));
    }
    public boolean cancel(Object token, long epoch, SqlAsyncReadGateV1.Ticket ticket) {
        return gate.cancel(token, epoch, ticket);
    }
    public SqlAsyncReadGateV1.Completion poll(Object token, long epoch, SqlAsyncReadGateV1.Ticket ticket) {
        return gate.poll(token, epoch, ticket);
    }
    /** Caller drains outstanding read first. Shutdown itself executes off the submitting thread. */
    public SqlAsyncReadGateV1.Ticket closeAsync(Object token, long epoch) {
        return gate.submitClose(token, epoch, () -> { session.close(token, epoch); return List.of(); });
    }
}
