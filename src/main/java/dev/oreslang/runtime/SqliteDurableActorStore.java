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
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;

import org.sqlite.BusyHandler;
import org.sqlite.SQLiteErrorCode;

/**
 * {@link DurableActorStore} in one SQLite file. Every operation runs in a
 * {@code BEGIN IMMEDIATE} transaction, which several that wait at once share, so owners in different processes that
 * use the same file are fenced from each other by the stored epoch.
 *
 * <p>An accepted message keeps its payload until its turn commits, and an
 * outgoing one until it is acknowledged. After that only the ID and digest
 * remain, as they are what recognizes a repeat, until {@link #forgetReceipts}.</p>
 *
 * <p>Trusted host code only. Calls block, so do not make them on an actor
 * carrier. The SQLite driver is supplied by the host.</p>
 */
public final class SqliteDurableActorStore implements SharedDurableActorStore, AutoCloseable {
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final String KEY = "tenant=? AND workflow=? AND run=? AND node=?";
    private static final String TYPE = "tenant=? AND workflow=? AND run=?";
    private static final byte[] PRUNED = new byte[0];
    private static final int WAITS = 25_000;

    private final Connection db;

    private SqliteDurableActorStore(Connection db) throws SQLException {
        this.db = db;
        // Another connection is writing. SQLite's own waits grow to 100 ms. A process that saves one
        // message after the other leaves the file free for much less than that in between, so the
        // others would hardly ever get it. This gives up after about 30 seconds.
        BusyHandler.setHandler(db, new BusyHandler() {
            @Override protected int callback(int times) {
                if (times >= WAITS) return 0;
                LockSupport.parkNanos(1_000_000);
                return 1;
            }
        });
        useLog();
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
        // At this time the newest message had this number. So numbers tell how old a message is.
        execute("CREATE TABLE IF NOT EXISTS durable_inbox_times ( at_ms INTEGER PRIMARY KEY, sequence INTEGER NOT NULL)");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_processes (
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, process TEXT NOT NULL,
                  shards INTEGER NOT NULL, until_ms INTEGER NOT NULL, lease_ms INTEGER NOT NULL,
                  PRIMARY KEY(tenant, workflow, run, process))""");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_shards (
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, shard INTEGER NOT NULL,
                  owner TEXT NOT NULL, epoch INTEGER NOT NULL CHECK(epoch > 0),
                  PRIMARY KEY(tenant, workflow, run, shard))""");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_actor_claims (
                  tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, node TEXT NOT NULL,
                  actor_epoch INTEGER NOT NULL, shard INTEGER NOT NULL, owner TEXT NOT NULL, shard_epoch INTEGER NOT NULL,
                  PRIMARY KEY(tenant, workflow, run, node))""");
        execute("""
                CREATE TABLE IF NOT EXISTS durable_state_schemas (
                  code_generation TEXT PRIMARY KEY, descriptor TEXT NOT NULL)""");
    }

    /**
     * A new file gets its write-ahead log. While another process does the same, SQLite says that the file is
     * locked and does not ask the busy handler, so this tries again for as long.
     */
    private void useLog() throws SQLException {
        for (int times = 0; ; times++) {
            try {
                execute("PRAGMA journal_mode=WAL");
                return;
            } catch (SQLException failure) {
                if ((failure.getErrorCode() & 0xff) != SQLiteErrorCode.SQLITE_BUSY.code || times >= WAITS) throw failure;
                LockSupport.parkNanos(1_000_000);
            }
        }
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

    @Override public synchronized List<SavedStates> savedStates(String tenantId, String workflowId, String runId) {
        return summary("""
                SELECT a.code_generation, g.actors, a.state FROM durable_actors a JOIN (
                  SELECT max(rowid) AS id, count(*) AS actors FROM durable_actors
                  WHERE tenant=? AND workflow=? AND run=? GROUP BY code_generation) g ON a.rowid=g.id
                ORDER BY a.code_generation""", tenantId, workflowId, runId,
                r -> new SavedStates(r.getString(1), r.getLong(2), r.getBytes(3)));
    }

    @Override public synchronized List<WaitingMessages> waitingMessages(String tenantId, String workflowId, String runId) {
        return summary("""
                SELECT count(*), max(payload) FROM durable_inbox
                WHERE tenant=? AND workflow=? AND run=? AND consumed=0 GROUP BY substr(payload,1,1)
                ORDER BY substr(payload,1,1)""", tenantId, workflowId, runId,
                r -> new WaitingMessages(r.getLong(1), r.getBytes(2)));
    }

    @Override public synchronized List<String> savedByOthers(String tenantId, String workflowId, String runId,
                                                             String codeGeneration, String after, int limit) {
        try (PreparedStatement q = prepare("""
                SELECT node FROM durable_actors WHERE tenant=? AND workflow=? AND run=? AND node>?
                AND code_generation<>? ORDER BY node LIMIT ?""", new Address(tenantId, workflowId, runId, "-"))) {
            q.setString(4, after);
            q.setString(5, codeGeneration);
            q.setInt(6, limit);
            List<String> nodes = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) nodes.add(r.getString(1));
            }
            return nodes;
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor summary failed", failure);
        }
    }

    @Override public synchronized Backlog backlog(String tenantId, String workflowId, String runId) {
        long[] waiting = new long[2];
        String of = " WHERE tenant=? AND workflow=? AND run=? AND ";
        try (PreparedStatement q = db.prepareStatement("SELECT (SELECT count(*) FROM durable_inbox" + of + "consumed=0), "
                + "(SELECT count(*) FROM durable_outbox" + of + "receipt_id IS NULL)")) {
            for (int i = 0; i < 6; i += 3) {
                q.setString(i + 1, tenantId);
                q.setString(i + 2, workflowId);
                q.setString(i + 3, runId);
            }
            try (ResultSet r = q.executeQuery()) {
                r.next();
                return new Backlog(r.getLong(1), r.getLong(2));
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor summary failed", failure);
        }
    }

    @Override public void convert(Address a, long epoch, Snapshot next, String convertedFrom) {
        byte[] state = checked(next.encodedState());
        transaction(() -> {
            requireActive(a, epoch);
            try (PreparedStatement u = db.prepareStatement(
                    "UPDATE durable_actors SET state_version=?, state=?, state_sha256=?, code_generation=? WHERE " + KEY
                            + " AND state_version=? AND code_generation=? AND format_version=? AND schema_version=?")) {
                u.setLong(1, next.stateVersion());
                u.setBytes(2, state);
                u.setString(3, digest(state));
                u.setString(4, next.codeGeneration());
                bind(u, 5, a);
                u.setLong(9, next.stateVersion() - 1);
                u.setString(10, convertedFrom);
                u.setInt(11, next.formatVersion());
                u.setInt(12, next.stateSchemaVersion());
                if (u.executeUpdate() != 1) throw new IllegalStateException("the saved state is not the one that was converted");
                return null;
            }
        });
    }

    @Override public void describeState(String codeGeneration, String descriptor) {
        transaction(() -> {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT OR IGNORE INTO durable_state_schemas (code_generation,descriptor) VALUES (?,?)")) {
                q.setString(1, codeGeneration);
                q.setString(2, descriptor);
                return q.executeUpdate();
            }
        });
    }

    @Override public synchronized String stateDescription(String codeGeneration) {
        try (PreparedStatement q = db.prepareStatement("SELECT descriptor FROM durable_state_schemas WHERE code_generation=?")) {
            q.setString(1, codeGeneration);
            try (ResultSet r = q.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable state description failed", failure);
        }
    }

    private interface Row<T> { T read(ResultSet r) throws SQLException; }

    private <T> List<T> summary(String sql, String tenantId, String workflowId, String runId, Row<T> row) {
        try (PreparedStatement q = db.prepareStatement(sql)) {
            q.setString(1, tenantId);
            q.setString(2, workflowId);
            q.setString(3, runId);
            List<T> rows = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) rows.add(row.read(r));
            }
            return rows;
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor summary failed", failure);
        }
    }

    @Override public boolean bootstrap(Address a, Snapshot initial) {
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

    @Override public Activation activate(Address a) {
        return transaction(() -> activateNow(a));
    }

    @Override public Activation activate(Address a, ShardClaim claim) {
        return transaction(() -> {
            if (!holdsNow(a.tenantId(), a.workflowId(), a.runId(), claim))
                throw new IllegalStateException("another process has shard " + claim.shard());
            Activation active = activateNow(a);
            change("INSERT OR REPLACE INTO durable_actor_claims "
                    + "(tenant,workflow,run,node,actor_epoch,shard,owner,shard_epoch) VALUES (?,?,?,?,?,?,?,?)",
                    a.tenantId(), a.workflowId(), a.runId(), a.nodeId(), active.epoch(),
                    (long) claim.shard(), claim.process(), claim.epoch());
            return active;
        });
    }

    /** In a transaction. */
    private Activation activateNow(Address a) throws SQLException {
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
    }

    @Override public List<Inbound> pullPending(Address a, long epoch, int limit) {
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
    @Override public boolean enqueue(Address a, Inbound message) {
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

    @Override public long commitTurn(Turn turn) {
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
                        || !r.getString(5).equals(turn.convertedFrom() == null ? next.codeGeneration() : turn.convertedFrom()))
                    throw new IllegalStateException("snapshot migration required");
            }
            requireShard(a, turn.epoch());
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
                    "UPDATE durable_actors SET state_version=?, state=?, state_sha256=?, code_generation=? WHERE " + KEY)) {
                u.setLong(1, next.stateVersion());
                u.setBytes(2, state);
                u.setString(3, digest(state));
                u.setString(4, next.codeGeneration());
                bind(u, 5, a);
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

    @Override public ReceiptPass beginReceiptPass(long now, long acceptedUntil) {
        return transaction(() -> {
            try (PreparedStatement u = db.prepareStatement("""
                    INSERT OR REPLACE INTO durable_inbox_times (at_ms,sequence)
                    SELECT ?, coalesce((SELECT seq FROM sqlite_sequence WHERE name='durable_inbox'),0)""")) {
                u.setLong(1, now);
                u.executeUpdate();
            }
            return new ReceiptPass(0, number("SELECT coalesce(max(sequence),0) FROM durable_inbox_times WHERE at_ms<=?", acceptedUntil));
        });
    }

    private record Live(String process, long shards) { }

    private record Held(String owner, long epoch) { }

    @Override public Shares share(String tenantId, String workflowId, String runId, String process,
                                               int shards, Duration lease, List<Integer> give) {
        return transaction(() -> {
            long now = System.currentTimeMillis(), time = lease.toMillis();
            // A lease that ends later than it can was made before the clock was set back.
            change("DELETE FROM durable_processes WHERE " + TYPE + " AND (until_ms<=? OR until_ms>?+lease_ms)",
                    tenantId, workflowId, runId, now, now);
            // Revoke every expired process, including shards outside a smaller
            // replacement layout. Keep epoch rows so later growth cannot replay a claim.
            // This process keeps what nobody took while it was late, so its keys go on without a new start.
            change("UPDATE durable_shards SET owner='' WHERE " + TYPE
                    + " AND owner<>'' AND owner NOT IN (SELECT process FROM durable_processes WHERE " + TYPE + ") AND NOT (owner=? AND shard<?)",
                    tenantId, workflowId, runId, tenantId, workflowId, runId, process, (long) shards);
            change("""
                    INSERT OR REPLACE INTO durable_processes (tenant,workflow,run,process,shards,until_ms,lease_ms)
                    VALUES (?,?,?,?,?,?,?)""", tenantId, workflowId, runId, process, (long) shards, now + time, time);
            List<Live> live = rows("SELECT process,shards FROM durable_processes WHERE " + TYPE + " ORDER BY process",
                    r -> new Live(r.getString(1), r.getLong(2)), tenantId, workflowId, runId);
            Set<String> names = new HashSet<>();
            int rank = 0;
            for (int i = 0; i < live.size(); i++) {
                Live one = live.get(i);
                if (one.shards() != shards) throw new IllegalStateException("process " + one.process()
                        + " divides the keys of " + runId + " into " + one.shards() + " shards, not " + shards);
                names.add(one.process());
                if (one.process().equals(process)) rank = i;
            }
            for (int shard : give)
                change("UPDATE durable_shards SET owner='' WHERE " + TYPE + " AND shard=? AND owner=?",
                        tenantId, workflowId, runId, (long) shard, process);

            int part = shards / live.size() + (rank < shards % live.size() ? 1 : 0);
            Map<Integer, Held> held = new HashMap<>();
            rows("SELECT shard,owner,epoch FROM durable_shards WHERE " + TYPE,
                    r -> held.put(r.getInt(1), new Held(r.getString(2), r.getLong(3))), tenantId, workflowId, runId);
            List<ShardClaim> claims = new ArrayList<>();
            held.forEach((shard, by) -> { if (by.owner().equals(process)) claims.add(new ShardClaim(process, shard, by.epoch())); });
            for (int shard = 0; shard < shards && claims.size() < part; shard++) {
                Held by = held.get(shard);
                if (by != null && names.contains(by.owner())) continue;
                long epoch = by == null ? 1 : Math.addExact(by.epoch(), 1);
                change("INSERT OR REPLACE INTO durable_shards (tenant,workflow,run,shard,owner,epoch) VALUES (?,?,?,?,?,?)",
                        tenantId, workflowId, runId, (long) shard, process, epoch);
                claims.add(new ShardClaim(process, shard, epoch));
            }
            return new Shares(List.copyOf(claims), claims.stream().map(ShardClaim::shard).sorted().skip(part).toList(),
                    claims.size() < part);
        });
    }

    @Override public void leave(String tenantId, String workflowId, String runId, String process) {
        transaction(() -> {
            change("UPDATE durable_shards SET owner='' WHERE " + TYPE + " AND owner=?", tenantId, workflowId, runId, process);
            return change("DELETE FROM durable_processes WHERE " + TYPE + " AND process=?", tenantId, workflowId, runId, process);
        });
    }

    @Override public synchronized boolean holds(String tenantId, String workflowId, String runId, ShardClaim claim) {
        return read(() -> holdsNow(tenantId, workflowId, runId, claim));
    }

    private boolean holdsNow(String tenantId, String workflowId, String runId, ShardClaim claim) throws SQLException {
        return !rows("SELECT 1 FROM durable_shards WHERE " + TYPE + " AND shard=? AND owner=? AND epoch=?", r -> true,
                tenantId, workflowId, runId, (long) claim.shard(), claim.process(), claim.epoch()).isEmpty();
    }

    @Override public synchronized long changes() {
        return read(() -> number("PRAGMA data_version"));
    }

    @Override public synchronized List<Inbound> unread(Address address) {
        return read(() -> pending(address, -1));
    }

    @Override public synchronized Arrived arrived(String tenantId, String workflowId, String runId, long after) {
        long[] last = {after};
        Set<String> keys = new LinkedHashSet<>();
        read(() -> rows("SELECT sequence,node FROM durable_inbox WHERE sequence>? AND consumed=0 AND " + TYPE + " ORDER BY sequence", r -> {
            last[0] = r.getLong(1);
            return keys.add(r.getString(2));
        }, after, tenantId, workflowId, runId));
        return new Arrived(last[0], List.copyOf(keys));
    }

    @Override public synchronized List<String> unfinished(String tenantId, String workflowId, String runId) {
        return read(() -> rows("SELECT node FROM durable_inbox WHERE " + TYPE + " AND consumed=0 UNION "
                + "SELECT node FROM durable_outbox WHERE " + TYPE + " AND receipt_id IS NULL", r -> r.getString(1),
                tenantId, workflowId, runId, tenantId, workflowId, runId));
    }

    private interface RowOf<T> { T of(ResultSet r) throws SQLException; }

    private <T> List<T> rows(String sql, RowOf<T> row, Object... values) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) q.setObject(i + 1, values[i]);
            List<T> found = new ArrayList<>();
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) found.add(row.of(r));
            }
            return found;
        }
    }

    private int change(String sql, Object... values) throws SQLException {
        try (PreparedStatement u = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) u.setObject(i + 1, values[i]);
            return u.executeUpdate();
        }
    }

    private static <T> T read(Operation<T> operation) {
        try {
            return operation.run();
        } catch (SQLException failure) {
            throw new IllegalStateException("SQLite durable actor read failed", failure);
        }
    }

    private record Old(long sequence, String key, String id) { }

    @Override public ReceiptPass forgetReceipts(String tenantId, String workflowId, String runId,
                                                             ReceiptPass pass, int limit) {
        return transaction(() -> {
            long seen = number("""
                    SELECT coalesce(max(sequence),0) FROM (SELECT sequence FROM durable_inbox
                    WHERE sequence>? AND sequence<=? ORDER BY sequence LIMIT ?)""", pass.after(), pass.last(), limit);
            if (seen == 0) return null;
            List<Old> found = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement("""
                    SELECT sequence,node,delivery_id FROM durable_inbox WHERE sequence>? AND sequence<=? AND consumed=1
                    AND tenant=? AND workflow=? AND run=?""")) {
                q.setLong(1, pass.after());
                q.setLong(2, seen);
                q.setString(3, tenantId);
                q.setString(4, workflowId);
                q.setString(5, runId);
                try (ResultSet r = q.executeQuery()) {
                    while (r.next()) found.add(new Old(r.getLong(1), r.getString(2), r.getString(3)));
                }
            }
            for (Old old : found) {
                // `0` comes after `/`. This may find the outputs of a message {ID}/..., which only
                // matter as long as they wait, too.
                Address a = new Address(tenantId, workflowId, runId, old.key());
                String outputs = " FROM durable_outbox WHERE " + KEY + " AND intent_id>? AND intent_id<?";
                try (PreparedStatement q = prepare("SELECT 1" + outputs + " AND receipt_id IS NULL LIMIT 1", a)) {
                    q.setString(5, old.id() + "/");
                    q.setString(6, old.id() + "0");
                    try (ResultSet r = q.executeQuery()) {
                        if (r.next()) continue;
                    }
                }
                try (PreparedStatement u = prepare("DELETE" + outputs, a)) {
                    u.setString(5, old.id() + "/");
                    u.setString(6, old.id() + "0");
                    u.executeUpdate();
                }
                try (PreparedStatement u = db.prepareStatement("DELETE FROM durable_inbox WHERE sequence=?")) {
                    u.setLong(1, old.sequence());
                    u.executeUpdate();
                }
            }
            return new ReceiptPass(seen, pass.last());
        });
    }

    private long number(String sql, long... values) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) q.setLong(i + 1, values[i]);
            try (ResultSet r = q.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    @Override public void hibernate(Address a, long epoch) {
        transaction(() -> {
            requireActive(a, epoch);
            try (PreparedStatement u = prepare("UPDATE durable_actors SET active=0 WHERE " + KEY, a)) {
                return u.executeUpdate();
            }
        });
    }

    @Override public boolean acknowledge(Address a, long epoch, String intentId, String receiptId) {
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

    // Bind the key epoch to its original shard claim, even before a new owner
    // has read this key. A subsequent local activation has a different epoch.
    // Run inside the same SQLite transaction as the guarded operation.
    private void requireShard(Address a, long epoch) throws SQLException {
        if (!rows("""
                SELECT 1 FROM durable_actor_claims c
                WHERE tenant=? AND workflow=? AND run=? AND node=? AND actor_epoch=?
                AND NOT EXISTS (SELECT 1 FROM durable_shards s
                  WHERE s.tenant=c.tenant AND s.workflow=c.workflow AND s.run=c.run
                    AND s.shard=c.shard AND s.owner=c.owner AND s.epoch=c.shard_epoch)""",
                r -> true, a.tenantId(), a.workflowId(), a.runId(), a.nodeId(), epoch).isEmpty())
            throw stale(a, epoch);
    }

    private void requireActive(Address a, long epoch) throws SQLException {
        requireShard(a, epoch);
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

    private static final class Work<T> {
        final Operation<T> operation;
        T value;
        RuntimeException failure;
        boolean done;
        final Semaphore turn = new Semaphore(0); // it is done, or it has to run the next group

        Work(Operation<T> operation) { this.operation = operation; }

        void run() throws SQLException { value = operation.run(); }
    }

    private static final int MOST_WORKS_AT_ONCE = 64;
    private final ArrayDeque<Work<?>> works = new ArrayDeque<>();
    private boolean working;

    /**
     * Runs the operation in a transaction and returns when the drive has it. Callers that wait for each
     * other share one transaction, since each commit takes as long as the drive needs, whatever is in
     * it: while one thread commits, others queue here, and then the first of them runs all. An operation
     * that fails is undone without the others. If the commit fails, all of them fail. Then the outcome
     * is unknown; activating again shows it.
     *
     * <p>Do not call it with the store's lock: then nobody could queue.</p>
     */
    private <T> T transaction(Operation<T> operation) {
        Work<T> mine = new Work<>(operation);
        boolean first;
        synchronized (works) {
            works.add(mine);
            first = !working;
            working = true;
        }
        if (!first) mine.turn.acquireUninterruptibly();
        if (!mine.done) runWaiting();
        if (mine.failure != null) throw mine.failure;
        return mine.value;
    }

    private void runWaiting() {
        List<Work<?>> group = new ArrayList<>();
        synchronized (works) {
            while (group.size() < MOST_WORKS_AT_ONCE && !works.isEmpty()) group.add(works.poll());
        }
        try {
            synchronized (this) { run(group); }
        } finally {
            for (Work<?> work : group) {
                work.done = true;
                work.turn.release();
            }
            synchronized (works) {
                if (works.isEmpty()) working = false;
                else works.peek().turn.release();
            }
        }
    }

    private void run(List<Work<?>> group) {
        boolean alone = group.size() == 1, committed = false;
        try {
            execute("BEGIN IMMEDIATE");
            for (Work<?> work : group) {
                if (!alone) execute("SAVEPOINT one");
                try {
                    work.run();
                } catch (SQLException | RuntimeException failure) {
                    work.failure = failed(failure);
                    if (alone) throw failure;
                    try { execute("ROLLBACK TO one"); }
                    catch (SQLException ended) { throw failure; } // the failure, such as a full disk, ended the whole transaction
                }
                if (!alone) execute("RELEASE one");
            }
            execute("COMMIT");
            committed = true;
        } catch (SQLException | RuntimeException failure) {
            for (Work<?> work : group) if (work.failure == null) work.failure = alone ? failed(failure) : failed(new SQLException(failure));
        } finally {
            if (!committed) try { execute("ROLLBACK"); } catch (SQLException ended) { } // some failures end it themselves
            for (Work<?> work : group) {
                if (!committed && work.failure == null) work.failure = new IllegalStateException("SQLite durable actor transaction was not committed");
            }
        }
    }

    private static RuntimeException failed(Exception failure) {
        return failure instanceof RuntimeException refused ? refused
                : new IllegalStateException("SQLite durable actor transaction failed", failure);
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
