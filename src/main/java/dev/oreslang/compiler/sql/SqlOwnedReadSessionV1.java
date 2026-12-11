package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Trusted synchronous owner-confined session reference, not an actor dispatcher. */
public final class SqlOwnedReadSessionV1 {
    private final Object owner;
    private final long generation;
    private final String schema;
    private final Connection connection;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile boolean closed;
    private boolean closeUncertain;

    private SqlOwnedReadSessionV1(Object owner, long generation, String schema, Connection connection) {
        this.owner = owner;
        this.generation = generation;
        this.schema = schema;
        this.connection = connection;
    }

    /** Trusted caller transfers exclusive connection ownership only on successful admission. */
    public static SqlOwnedReadSessionV1 open(Object owner, long generation, String expectedSchema,
                                             String admittedSchema, Connection connection) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(connection);
        if (generation <= 0 || expectedSchema == null || !expectedSchema.matches("[0-9a-f]{64}")
                || !expectedSchema.equals(admittedSchema))
            throw new IllegalArgumentException("E_SQL_SESSION_ADMISSION");
        return new SqlOwnedReadSessionV1(owner, generation, expectedSchema, connection);
    }

    private void authorize(Object token, long epoch, String planSchema) {
        if (token != owner || epoch != generation || !schema.equals(planSchema))
            throw new IllegalArgumentException("E_SQL_SESSION_OWNER_OR_SCHEMA");
    }

    private void enter() {
        if (!busy.compareAndSet(false, true)) throw new IllegalStateException("E_SQL_SESSION_BUSY");
    }

    @FunctionalInterface
    interface ReadWork { List<List<Object>> read(Connection owned) throws SQLException; }

    /** Package-private: only checked read adapters may supply work. No connection escapes. */
    List<List<Object>> read(Object token, long epoch, String planSchema, ReadWork work) throws SQLException {
        authorize(token, epoch, planSchema);
        Objects.requireNonNull(work);
        enter();
        try {
            if (closed) throw new IllegalStateException("E_SQL_SESSION_CLOSED");
            try {
                return Objects.requireNonNull(work.read(connection));
            } catch (SQLException | RuntimeException | Error failure) {
                // Unknown driver/cursor cleanup state: never reuse this connection.
                closed = true;
                try { connection.close(); }
                catch (SQLException | RuntimeException | Error cleanup) {
                    closeUncertain = true;
                    if (cleanup != failure) failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } finally { busy.set(false); }
    }

    /** A close racing a read reports BUSY; the owner must retry after drain. */
    public void close(Object token, long epoch) throws SQLException {
        authorize(token, epoch, schema);
        enter();
        try {
            if (closed) {
                if (closeUncertain) throw new SQLException("E_SQL_SESSION_CLOSE_UNCERTAIN");
                return;
            }
            // Terminal even if the driver reports an uncertain close.
            closed = true;
            try { connection.close(); }
            catch (SQLException | RuntimeException | Error failure) {
                closeUncertain = true;
                throw failure;
            }
        } finally { busy.set(false); }
    }
}
