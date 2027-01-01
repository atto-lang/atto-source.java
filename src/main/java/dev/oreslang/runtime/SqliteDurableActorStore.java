package dev.oreslang.runtime;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * {@link DurableActorStore} in one SQLite file. Every operation is one
 * {@code BEGIN IMMEDIATE} transaction, so owners in different processes that
 * use the same file are fenced from each other by the stored epoch.
 *
 * <p>An accepted message keeps its payload until its turn commits, and an
 * outgoing one until it is acknowledged. After that only the ID and digest
 * remain: they are what recognizes a repeat.</p>
 *
 * <p>Trusted host code only. Calls block, so do not make them on an actor
 * carrier. The SQLite driver is supplied by the host.</p>
 */
public final class SqliteDurableActorStore implements DurableActorStore, AutoCloseable {
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final String KEY = "tenant=? AND workflow=? AND run=? AND node=?";
    private static final byte[] PRUNED = new byte[0];

    private final Connection db;

    private SqliteDurableActorStore(Connection db) throws SQLException {
        this.db = db;
        execute("PRAGMA busy_timeout=5000");
        execute("PRAGMA journal_mode=WAL");
        execute("PRAGMA synchronous=FULL");
        execute("PRAGMA fullfsync=ON"); // macOS: a plain fsync may stay in the drive's cache
        execute("PRAGMA foreign_keys=ON");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_actors (
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, node TEXT NOT NULL,
                  epoch INTEGER NOT NULL DEFAULT 0 CHECK(epoch >= 0),
                  active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1)),
                  format_version INTEGER NOT NULL, schema_version INTEGER NOT NULL,
                  code_generation TEXT NOT NULL,
                  state_version INTEGER NOT NULL CHECK(state_version >= 0),
                  state BLOB NOT NULL, state_sha256 TEXT NOT NULL,
                  PRIMARY KEY(tenant, workflow, run, node))""");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_inbox (
                  sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, node TEXT NOT NULL,
                  delivery_id TEXT NOT NULL, payload BLOB NOT NULL, payload_sha256 TEXT NOT NULL,
                  consumed INTEGER NOT NULL DEFAULT 0 CHECK(consumed IN (0,1)),
                  UNIQUE(tenant, workflow, run, node, delivery_id),
                  FOREIGN KEY(tenant, workflow, run, node) REFERENCES durable_actors(tenant, workflow, run, node))""");
        execute("""
                CREATE INDEX IF NOT EXISTS durable_inbox_pending
                ON durable_inbox(tenant, workflow, run, node, sequence) WHERE consumed=0""");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_outbox (
                  sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, node TEXT NOT NULL,
                  intent_id TEXT NOT NULL, idempotency_key TEXT NOT NULL,
                  payload BLOB NOT NULL, receipt_id TEXT,
                  UNIQUE(tenant, workflow, run, node, intent_id),
                  UNIQUE(tenant, workflow, run, node, idempotency_key),
                  FOREIGN KEY(tenant, workflow, run, node) REFERENCES durable_actors(tenant, workflow, run, node))""");
        execute("""
                CREATE INDEX IF NOT EXISTS durable_outbox_pending
                ON durable_outbox(tenant, workflow, run, node, sequence) WHERE receipt_id IS NULL""");
    }

    /** The host chooses the file; a guest must never be able to. */
    public static SqliteDurableActorStore open(Path file) throws SQLException {
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + Objects.requireNonNull(file, "file").toAbsolutePath());
        try {
            return new SqliteDurableActorStore(db);
        } catch (RuntimeException | SQLException failure) {
            try { db.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    @Override public synchronized boolean exists(Address a) {
        try (PreparedStatement q = prepare("SELECT 1 FROM durable_actors WHERE " + KEY, a);
             ResultSet r = q.executeQuery()) {
            return r.next();
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor lookup failed", failure);
        }
    }

    @Override public synchronized boolean bootstrap(Address a, Snapshot initial) {
        if (initial.stateVersion() != 0) throw new IllegalArgumentException("initial state version must be zero");
        byte[] state = checked(initial.encodedState());
        return transaction(() -> {
            try (PreparedStatement q = prepare("""
                    INSERT OR IGNORE INTO durable_actors
                    (tenant,workflow,run,node,format_version,schema_version,code_generation,state_version,state,state_sha256)
                    VALUES (?,?,?,?,?,?,?,0,?,?)""", a)) {
                q.setInt(5, initial.formatVersion());
                q.setInt(6, initial.stateSchemaVersion());
                q.setString(7, initial.codeGeneration());
                q.setBytes(8, state);
                q.setString(9, digest(state));
                return q.executeUpdate() == 1;
            }
        });
    }

    @Override public synchronized Activation activate(Address a) {
        return transaction(() -> {
            try (PreparedStatement u = prepare(
                    "UPDATE durable_actors SET active=1, epoch=epoch+1 WHERE " + KEY + " AND epoch < 9223372036854775807", a)) {
                if (u.executeUpdate() != 1) throw new IllegalStateException("actor not provisioned or epoch exhausted");
            }
            long epoch;
            Snapshot snapshot;
            try (PreparedStatement q = prepare("""
                    SELECT epoch,format_version,schema_version,code_generation,state_version,state,state_sha256
                    FROM durable_actors WHERE\s""" + KEY, a);
                 ResultSet r = q.executeQuery()) {
                r.next();
                byte[] state = r.getBytes(6);
                if (!digest(state).equals(r.getString(7))) throw new IllegalStateException("saved state checksum mismatch");
                epoch = r.getLong(1);
                snapshot = new Snapshot(r.getInt(2), r.getInt(3), r.getString(4), r.getLong(5), state);
            }
            List<Inbound> inbox = pending(a, -1);
            List<Outbound> outbox = new ArrayList<>();
            try (PreparedStatement q = prepare("SELECT intent_id,idempotency_key,payload FROM durable_outbox WHERE "
                    + KEY + " AND receipt_id IS NULL ORDER BY sequence", a);
                 ResultSet r = q.executeQuery()) {
                while (r.next()) outbox.add(new Outbound(r.getString(1), r.getString(2), r.getBytes(3)));
            }
            return new Activation(epoch, snapshot, inbox, outbox);
        });
    }

    @Override public synchronized List<Inbound> pullPending(Address a, long epoch, int limit) {
        if (limit < 1 || limit > MAX_PULL_BATCH) throw new IllegalArgumentException("pull limit " + limit);
        return transaction(() -> {
            requireActive(a, epoch);
            return pending(a, limit);
        });
    }

    private List<Inbound> pending(Address a, int limit) throws SQLException {
        List<Inbound> inbox = new ArrayList<>();
        try (PreparedStatement q = prepare("SELECT delivery_id,payload FROM durable_inbox WHERE "
                + KEY + " AND consumed=0 ORDER BY sequence LIMIT " + limit, a);
             ResultSet r = q.executeQuery()) {
            while (r.next()) inbox.add(new Inbound(r.getString(1), r.getBytes(2)));
        }
        return inbox;
    }

    /** False for a repeat. The same ID with other contents is an error, also after the first was consumed. */
    @Override public synchronized boolean enqueue(Address a, Inbound message) {
        byte[] payload = checked(message.payload());
        String digest = digest(payload);
        return transaction(() -> {
            try (PreparedStatement q = prepare("""
                    INSERT INTO durable_inbox (tenant,workflow,run,node,delivery_id,payload,payload_sha256)
                    VALUES (?,?,?,?,?,?,?) ON CONFLICT(tenant,workflow,run,node,delivery_id) DO NOTHING""", a)) {
                q.setString(5, message.deliveryId());
                q.setBytes(6, payload);
                q.setString(7, digest);
                if (q.executeUpdate() == 1) return true;
            }
            try (PreparedStatement q = prepare("SELECT payload_sha256 FROM durable_inbox WHERE " + KEY + " AND delivery_id=?", a)) {
                q.setString(5, message.deliveryId());
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next() || !digest.equals(r.getString(1)))
                        throw new IllegalArgumentException("delivery ID reused with other contents: " + message.deliveryId());
                }
            }
            return false;
        });
    }

    @Override public synchronized long commitTurn(Turn turn) {
        Address a = turn.address();
        Snapshot next = turn.nextSnapshot();
        byte[] state = checked(next.encodedState());
        for (Outbound outbound : turn.outgoing()) checked(outbound.payload());
        return transaction(() -> {
            try (PreparedStatement q = prepare("""
                    SELECT epoch,active,format_version,schema_version,code_generation,state_version
                    FROM durable_actors WHERE\s""" + KEY, a);
                 ResultSet r = q.executeQuery()) {
                if (!r.next() || r.getLong(1) != turn.epoch() || r.getInt(2) != 1) throw stale(a, turn.epoch());
                if (r.getLong(6) != turn.expectedStateVersion())
                    throw new IllegalStateException("state version is " + r.getLong(6) + ", not " + turn.expectedStateVersion());
                if (r.getInt(3) != next.formatVersion() || r.getInt(4) != next.stateSchemaVersion()
                        || !r.getString(5).equals(next.codeGeneration()))
                    throw new IllegalStateException("snapshot migration required");
            }
            List<Inbound> oldest = pending(a, 1);
            if (oldest.isEmpty() || !oldest.get(0).deliveryId().equals(turn.consumedDeliveryId()))
                throw new IllegalStateException("not the oldest pending delivery: " + turn.consumedDeliveryId());
            try (PreparedStatement u = db.prepareStatement(
                    "UPDATE durable_inbox SET consumed=1, payload=? WHERE " + KEY + " AND delivery_id=?")) {
                u.setBytes(1, PRUNED);
                bind(u, 2, a);
                u.setString(6, turn.consumedDeliveryId());
                u.executeUpdate();
            }
            try (PreparedStatement u = db.prepareStatement(
                    "UPDATE durable_actors SET state_version=?, state=?, state_sha256=? WHERE " + KEY)) {
                u.setLong(1, next.stateVersion());
                u.setBytes(2, state);
                u.setString(3, digest(state));
                bind(u, 4, a);
                u.executeUpdate();
            }
            for (Outbound outbound : turn.outgoing()) {
                try (PreparedStatement u = prepare("""
                        INSERT INTO durable_outbox (tenant,workflow,run,node,intent_id,idempotency_key,payload)
                        VALUES (?,?,?,?,?,?,?)""", a)) {
                    u.setString(5, outbound.intentId());
                    u.setString(6, outbound.idempotencyKey());
                    u.setBytes(7, outbound.payload());
                    u.executeUpdate(); // a repeated ID or key fails the whole turn
                }
            }
            return next.stateVersion();
        });
    }

    @Override public synchronized void hibernate(Address a, long epoch) {
        transaction(() -> {
            requireActive(a, epoch);
            try (PreparedStatement u = prepare("UPDATE durable_actors SET active=0 WHERE " + KEY, a)) {
                return u.executeUpdate();
            }
        });
    }

    @Override public synchronized boolean acknowledge(Address a, long epoch, String intentId, String receiptId) {
        if (receiptId == null || receiptId.isBlank()) throw new IllegalArgumentException("receiptId must not be blank");
        return transaction(() -> {
            requireActive(a, epoch);
            try (PreparedStatement q = prepare("SELECT receipt_id FROM durable_outbox WHERE " + KEY + " AND intent_id=?", a)) {
                q.setString(5, intentId);
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) return false;
                    if (r.getString(1) != null) return receiptId.equals(r.getString(1));
                }
            }
            try (PreparedStatement u = db.prepareStatement(
                    "UPDATE durable_outbox SET receipt_id=?, payload=? WHERE " + KEY + " AND intent_id=?")) {
                u.setString(1, receiptId);
                u.setBytes(2, PRUNED);
                bind(u, 3, a);
                u.setString(7, intentId);
                return u.executeUpdate() == 1;
            }
        });
    }

    private void requireActive(Address a, long epoch) throws SQLException {
        try (PreparedStatement q = prepare("SELECT 1 FROM durable_actors WHERE " + KEY + " AND epoch=? AND active=1", a)) {
            q.setLong(5, epoch);
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) throw stale(a, epoch);
            }
        }
    }

    private static IllegalStateException stale(Address a, long epoch) {
        return new IllegalStateException("epoch " + epoch + " no longer owns " + a.nodeId());
    }

    private interface Operation<T> { T run() throws SQLException; }

    /** A failure from COMMIT itself leaves the outcome unknown; activating again shows it. */
    private <T> T transaction(Operation<T> operation) {
        try {
            execute("BEGIN IMMEDIATE");
            try {
                T value = operation.run();
                execute("COMMIT");
                return value;
            } catch (SQLException | RuntimeException failure) {
                try { execute("ROLLBACK"); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor transaction failed", failure);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Statement s = db.createStatement()) { s.execute(sql); }
    }

    /** Binds the address to parameters 1 to 4. */
    private PreparedStatement prepare(String sql, Address a) throws SQLException {
        PreparedStatement q = db.prepareStatement(sql);
        bind(q, 1, a);
        return q;
    }

    private static void bind(PreparedStatement q, int first, Address a) throws SQLException {
        q.setString(first, a.tenantId());
        q.setString(first + 1, a.workflowId());
        q.setString(first + 2, a.runId());
        q.setString(first + 3, a.nodeId());
    }

    private static byte[] checked(byte[] bytes) {
        if (bytes.length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("durable actor payload exceeds 16 MiB");
        return bytes;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    @Override public synchronized void close() throws SQLException { db.close(); }
}
