package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.util.List;
import java.util.Objects;

/** Host-only composition of one owned connection and its asynchronous gate. */
public final class SqlAsyncOwnedSessionV1 {
    public enum Drain { DRAINING, CLEANUP_BACKPRESSURE, CLOSED, CLOSE_FAILED }
    private final Object owner, supervisor;
    private final long generation;
    private final String schema;
    private final SqlOwnedReadSessionV1 session;
    private final SqlAsyncReadGateV1 gate;
    private SqlAsyncReadGateV1.Ticket pending;
    private boolean terminating;
    private Drain terminal;

    private SqlAsyncOwnedSessionV1(Object owner, long generation, String schema, Connection connection,
                                  SqlAsyncBudgetV1 budget, Object supervisor) {
        Objects.requireNonNull(budget);
        this.supervisor = Objects.requireNonNull(supervisor);
        if (supervisor == owner) throw new IllegalArgumentException("E_SQL_SUPERVISOR_IDENTITY");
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
        return open(owner, generation, schema, connection, budget, new Object());
    }
    static SqlAsyncOwnedSessionV1 open(Object owner, long generation, String schema, Connection connection,
                                      SqlAsyncBudgetV1 budget, Object supervisor) {
        return new SqlAsyncOwnedSessionV1(owner, generation, schema, connection, budget, supervisor);
    }
    private void authorizeOwner(Object token, long epoch) {
        if (token != owner || epoch != generation) throw new IllegalArgumentException("E_SQL_ASYNC_OWNER_OR_SCHEMA");
        if (terminating) throw new IllegalStateException("E_SQL_ASYNC_TERMINATED");
    }
    synchronized void authorize(Object token, long epoch, String fingerprint) {
        authorizeOwner(token, epoch);
        if (!schema.equals(fingerprint)) throw new IllegalArgumentException("E_SQL_ASYNC_OWNER_OR_SCHEMA");
    }
    synchronized SqlAsyncReadGateV1.Ticket submit(Object token, long epoch, String fingerprint, SqlOwnedReadSessionV1.ReadWork work) {
        authorize(token, epoch, fingerprint);
        Objects.requireNonNull(work);
        pending = gate.submit(token, epoch, () -> session.read(token, epoch, fingerprint, work));
        return pending;
    }
    public synchronized boolean cancel(Object token, long epoch, SqlAsyncReadGateV1.Ticket ticket) {
        authorizeOwner(token, epoch);
        return gate.cancel(token, epoch, ticket);
    }
    public synchronized SqlAsyncReadGateV1.Completion poll(Object token, long epoch, SqlAsyncReadGateV1.Ticket ticket) {
        authorizeOwner(token, epoch);
        return consume(ticket);
    }
    private SqlAsyncReadGateV1.Completion consume(SqlAsyncReadGateV1.Ticket ticket) {
        var result = gate.poll(owner, generation, ticket);
        if (result.status() != SqlAsyncReadGateV1.Status.PENDING && result.status() != SqlAsyncReadGateV1.Status.STALE) {
            pending = null;
            if (ticket.serial() == Long.MAX_VALUE)
                terminal = result.status() == SqlAsyncReadGateV1.Status.READY ? Drain.CLOSED : Drain.CLOSE_FAILED;
        }
        return result;
    }
    /** Caller drains outstanding read first. Shutdown itself executes off the submitting thread. */
    public synchronized SqlAsyncReadGateV1.Ticket closeAsync(Object token, long epoch) {
        authorizeOwner(token, epoch);
        pending = gate.submitClose(token, epoch, this::cleanup);
        return pending;
    }
    private List<List<Object>> cleanup() throws java.sql.SQLException {
        session.close(owner, generation);
        return List.of();
    }
    /** Trusted supervisor drives termination nonwaitingly; no result is returned to a dead owner. */
    public synchronized Drain advanceTermination(Object token, long epoch) {
        if (token != supervisor || epoch != generation) throw new IllegalArgumentException("E_SQL_SUPERVISOR_IDENTITY");
        terminating = true;
        if (terminal != null) return terminal;
        if (pending != null) {
            if (pending.serial() != Long.MAX_VALUE) gate.cancel(owner, generation, pending);
            var completion = consume(pending);
            if (completion.status() == SqlAsyncReadGateV1.Status.PENDING) return Drain.DRAINING;
            if (completion.status() == SqlAsyncReadGateV1.Status.STALE) throw new IllegalStateException("E_SQL_SUPERVISOR_TRACKING");
            if (terminal != null) return terminal;
        }
        pending = gate.trySubmitClose(owner, generation, this::cleanup);
        return pending == null ? Drain.CLEANUP_BACKPRESSURE : Drain.DRAINING;
    }
}
