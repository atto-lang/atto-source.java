package dev.oreslang.runtime;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import javax.sql.DataSource;

/**
 * {@link SharedDurableActorStore} in PostgreSQL 13 or later, for processes on several machines. It
 * follows the rules of {@link SqliteDurableActorStore}, and the two differ only in what a server
 * needs:
 *
 * <ul>
 * <li>Writes to one key wait for each other, and writes to different keys do not. A key's messages
 * are numbered while its row is locked, so their order is that of their commits.</li>
 * <li>Times are the server's, as the clocks of machines differ.</li>
 * <li>If the connection is lost or the server restarts, an operation is tried again for 30 seconds.
 * A commit whose answer was lost may have happened; the next try finds out.</li>
 * <li>A process that stops in the middle of a transaction loses it after 10 seconds, so that it
 * does not keep the others waiting.</li>
 * </ul>
 *
 * <p>{@link PostgresDurableActorStore} is another store with other tables and rules; do not use both
 * for one actor.</p>
 *
 * <p>Trusted host code only. Calls block, so do not make them on an actor carrier. The driver and a
 * connection pool are supplied by the host: each running call has one connection.</p>
 */
public final class AttoPostgresActorStoreV1 implements SharedDurableActorStore {
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final String KEY = "tenant=? AND workflow=? AND run=? AND node=?";
    private static final String TYPE = "tenant=? AND workflow=? AND run=?";
    private static final String NOW = "(extract(epoch FROM clock_timestamp())*1000)::bigint";
    private static final long KEEP_TRYING = TimeUnit.SECONDS.toNanos(30);

    /**
     * The order of the text columns must not depend on the database's language. {@code added} is the
     * number of the transaction that stored the message, see {@link #arrived}.
     */
    private static final String TABLES = """
            CREATE TABLE IF NOT EXISTS atto_durable_actors (
              tenant TEXT COLLATE "C" NOT NULL, workflow TEXT COLLATE "C" NOT NULL,
              run TEXT COLLATE "C" NOT NULL, node TEXT COLLATE "C" NOT NULL,
              epoch BIGINT NOT NULL DEFAULT 0 CHECK(epoch >= 0), active BOOLEAN NOT NULL DEFAULT false,
              format_version INTEGER NOT NULL, schema_version INTEGER NOT NULL, code_generation TEXT COLLATE "C" NOT NULL,
              state_version BIGINT NOT NULL CHECK(state_version >= 0), state BYTEA NOT NULL, state_sha256 TEXT NOT NULL,
              PRIMARY KEY(tenant, workflow, run, node));
            CREATE TABLE IF NOT EXISTS atto_durable_inbox (
              sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
              tenant TEXT COLLATE "C" NOT NULL, workflow TEXT COLLATE "C" NOT NULL,
              run TEXT COLLATE "C" NOT NULL, node TEXT COLLATE "C" NOT NULL,
              delivery_id TEXT COLLATE "C" NOT NULL, payload BYTEA NOT NULL, payload_sha256 TEXT NOT NULL,
              consumed BOOLEAN NOT NULL DEFAULT false,
              added BIGINT NOT NULL DEFAULT (pg_current_xact_id()::text::bigint),
              UNIQUE(tenant, workflow, run, node, delivery_id),
              FOREIGN KEY(tenant, workflow, run, node) REFERENCES atto_durable_actors(tenant, workflow, run, node));
            CREATE INDEX IF NOT EXISTS atto_durable_inbox_pending
              ON atto_durable_inbox(tenant, workflow, run, node, sequence) WHERE NOT consumed;
            CREATE INDEX IF NOT EXISTS atto_durable_inbox_added ON atto_durable_inbox(added) WHERE NOT consumed;
            CREATE TABLE IF NOT EXISTS atto_durable_outbox (
              sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
              tenant TEXT COLLATE "C" NOT NULL, workflow TEXT COLLATE "C" NOT NULL,
              run TEXT COLLATE "C" NOT NULL, node TEXT COLLATE "C" NOT NULL,
              intent_id TEXT COLLATE "C" NOT NULL, idempotency_key TEXT COLLATE "C" NOT NULL,
              payload BYTEA NOT NULL, receipt_id TEXT,
              UNIQUE(tenant, workflow, run, node, intent_id),
              UNIQUE(tenant, workflow, run, node, idempotency_key),
              FOREIGN KEY(tenant, workflow, run, node) REFERENCES atto_durable_actors(tenant, workflow, run, node));
            CREATE INDEX IF NOT EXISTS atto_durable_outbox_pending
              ON atto_durable_outbox(tenant, workflow, run, node, sequence) WHERE receipt_id IS NULL;
            CREATE TABLE IF NOT EXISTS atto_durable_inbox_times ( at_ms BIGINT PRIMARY KEY, sequence BIGINT NOT NULL);
            CREATE TABLE IF NOT EXISTS atto_durable_processes (
              tenant TEXT COLLATE "C" NOT NULL, workflow TEXT COLLATE "C" NOT NULL, run TEXT COLLATE "C" NOT NULL,
              process TEXT COLLATE "C" NOT NULL, shards INTEGER NOT NULL, until_ms BIGINT NOT NULL, lease_ms BIGINT NOT NULL,
              PRIMARY KEY(tenant, workflow, run, process));
            CREATE TABLE IF NOT EXISTS atto_durable_actor_claims (
              tenant TEXT NOT NULL, workflow TEXT NOT NULL, run TEXT NOT NULL, node TEXT NOT NULL,
              actor_epoch BIGINT NOT NULL, shard INTEGER NOT NULL, owner TEXT NOT NULL, shard_epoch BIGINT NOT NULL,
              PRIMARY KEY(tenant, workflow, run, node));
            CREATE TABLE IF NOT EXISTS atto_durable_shards (
              tenant TEXT COLLATE "C" NOT NULL, workflow TEXT COLLATE "C" NOT NULL, run TEXT COLLATE "C" NOT NULL,
              shard INTEGER NOT NULL, owner TEXT COLLATE "C" NOT NULL, epoch BIGINT NOT NULL CHECK(epoch > 0),
              PRIMARY KEY(tenant, workflow, run, shard));
            CREATE TABLE IF NOT EXISTS atto_durable_state_schemas (
              code_generation TEXT COLLATE "C" PRIMARY KEY, descriptor TEXT NOT NULL)""";

    private final DataSource source;

    /** Creates the tables that are missing, in the schema that the connections use. */
    public AttoPostgresActorStoreV1(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
        transaction((t, again) -> {
            for (String setting : List.of("fsync", "synchronous_commit"))
                if (t.rows("SHOW " + setting, r -> r.getString(1)).contains("off"))
                    throw new IllegalStateException("PostgreSQL has " + setting + "=off, so it may lose what it has confirmed");
            t.lock("tables"); // two that create the same table at once can fail
            t.execute(TABLES);
            return null;
        });
    }

    private interface RowOf<T> { T of(ResultSet r) throws SQLException; }

    /** @param again an earlier try may have happened: its commit got no answer */
    private interface Operation<T> { T run(Work t, boolean again) throws SQLException; }

    /** An open transaction. */
    private record Work(Connection db) {
        void execute(String sql) throws SQLException {
            try (Statement s = db.createStatement()) { s.execute(sql); }
        }

        <T> List<T> rows(String sql, RowOf<T> row, Object... values) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(sql)) {
                for (int i = 0; i < values.length; i++) q.setObject(i + 1, values[i]);
                List<T> found = new ArrayList<>();
                try (ResultSet r = q.executeQuery()) {
                    while (r.next()) found.add(row.of(r));
                }
                return found;
            }
        }

        int change(String sql, Object... values) throws SQLException {
            try (PreparedStatement u = db.prepareStatement(sql)) {
                for (int i = 0; i < values.length; i++) u.setObject(i + 1, values[i]);
                return u.executeUpdate();
            }
        }

        /** Until the end of the transaction, for one caller at a time. */
        void lock(String name) throws SQLException {
            rows("SELECT pg_advisory_xact_lock(hashtextextended(?, 4702111234474983745))", r -> true, "atto durable " + name);
        }

        /** The row stays as it is until the end of the transaction. */
        Stored stored(Address a) throws SQLException {
            List<Stored> found = rows("""
                    SELECT epoch,active,format_version,schema_version,code_generation,state_version
                    FROM atto_durable_actors WHERE\s""" + KEY + " FOR NO KEY UPDATE",
                    r -> new Stored(r.getLong(1), r.getBoolean(2), r.getInt(3), r.getInt(4), r.getString(5), r.getLong(6)), of(a));
            return found.isEmpty() ? null : found.get(0);
        }

        Stored requireActive(Address a, long epoch) throws SQLException {
            Stored stored = stored(a);
            if (stored == null || stored.epoch() != epoch || !stored.active())
                throw new IllegalStateException("epoch " + epoch + " no longer owns " + a.nodeId());
            // stored() locked the actor. Activations replace its binding under
            // that lock. Hold the matched shard row until commit as well, so
            // a transfer cannot fit between this check and the guarded write.
            var claims = rows("SELECT owner,shard,shard_epoch FROM atto_durable_actor_claims WHERE "
                    + KEY + " AND actor_epoch=?", r -> new ShardClaim(r.getString(1), r.getInt(2), r.getLong(3)),
                    of(a, epoch));
            if (!claims.isEmpty() && !holdsNow(this, a.tenantId(), a.workflowId(), a.runId(), claims.get(0), " FOR SHARE"))
                throw new IllegalStateException("epoch " + epoch + " no longer owns " + a.nodeId());
            return stored;
        }

        List<Inbound> pending(Address a, int limit) throws SQLException {
            return rows("SELECT delivery_id,payload FROM atto_durable_inbox WHERE " + KEY
                    + " AND NOT consumed ORDER BY sequence" + (limit < 0 ? "" : " LIMIT " + limit),
                    r -> new Inbound(r.getString(1), r.getBytes(2)), of(a));
        }
    }

    private record Stored(long epoch, boolean active, int format, int schema, String generation, long version) { }

    private static Object[] of(Address a, Object... more) {
        Object[] all = new Object[4 + more.length];
        all[0] = a.tenantId();
        all[1] = a.workflowId();
        all[2] = a.runId();
        all[3] = a.nodeId();
        System.arraycopy(more, 0, all, 4, more.length);
        return all;
    }

    /** Returns when the server has committed. */
    private <T> T transaction(Operation<T> operation) {
        long began = System.nanoTime();
        boolean again = false;
        for (long wait = 1_000_000; ; wait = Math.min(2 * wait, 250_000_000)) {
            boolean committing = false;
            try (Connection db = source.getConnection()) {
                try {
                    db.setAutoCommit(false);
                    db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    Work work = new Work(db);
                    work.execute("SET LOCAL idle_in_transaction_session_timeout='10s'");
                    T value = operation.run(work, again);
                    committing = true;
                    db.commit();
                    return value;
                } catch (SQLException | RuntimeException failure) {
                    try { db.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                    throw failure;
                }
            } catch (SQLException failure) {
                if (!passes(failure) || System.nanoTime() - began > KEEP_TRYING)
                    throw new IllegalStateException("PostgreSQL durable actor transaction failed", failure);
                again |= committing;
            }
            LockSupport.parkNanos(wait);
        }
    }

    /** No connection, a server that stops or starts, a transaction that took too long, or a conflict. */
    private static boolean passes(SQLException failure) {
        String state = String.valueOf(failure.getSQLState());
        return state.startsWith("08") || state.startsWith("57P0") || state.startsWith("40")
                || state.equals("25P03") || state.equals("53300");
    }

    @Override public boolean exists(Address a) {
        return transaction((t, again) -> !t.rows("SELECT 1 FROM atto_durable_actors WHERE " + KEY, r -> true, of(a)).isEmpty());
    }

    @Override public List<SavedStates> savedStates(String tenantId, String workflowId, String runId) {
        return transaction((t, again) -> t.rows("""
                SELECT DISTINCT ON (code_generation) code_generation, count(*) OVER (PARTITION BY code_generation), state
                FROM atto_durable_actors WHERE\s""" + TYPE + " ORDER BY code_generation",
                r -> new SavedStates(r.getString(1), r.getLong(2), r.getBytes(3)), tenantId, workflowId, runId));
    }

    @Override public List<WaitingMessages> waitingMessages(String tenantId, String workflowId, String runId) {
        return transaction((t, again) -> t.rows("""
                SELECT DISTINCT ON (substring(payload FROM 1 FOR 1))
                  count(*) OVER (PARTITION BY substring(payload FROM 1 FOR 1)), payload
                FROM atto_durable_inbox WHERE\s""" + TYPE + " AND NOT consumed ORDER BY substring(payload FROM 1 FOR 1), payload DESC",
                r -> new WaitingMessages(r.getLong(1), r.getBytes(2)), tenantId, workflowId, runId));
    }

    @Override public List<String> savedByOthers(String tenantId, String workflowId, String runId, String codeGeneration,
                                                String after, int limit) {
        return transaction((t, again) -> t.rows("SELECT node FROM atto_durable_actors WHERE " + TYPE
                + " AND node>? AND code_generation<>? ORDER BY node LIMIT ?", r -> r.getString(1),
                tenantId, workflowId, runId, after, codeGeneration, limit));
    }

    @Override public Backlog backlog(String tenantId, String workflowId, String runId) {
        return transaction((t, again) -> t.rows("SELECT (SELECT count(*) FROM atto_durable_inbox WHERE " + TYPE + " AND NOT consumed), "
                + "(SELECT count(*) FROM atto_durable_outbox WHERE " + TYPE + " AND receipt_id IS NULL)",
                r -> new Backlog(r.getLong(1), r.getLong(2)), tenantId, workflowId, runId, tenantId, workflowId, runId).get(0));
    }

    @Override public void describeState(String codeGeneration, String descriptor) {
        transaction((t, again) -> t.change("INSERT INTO atto_durable_state_schemas (code_generation,descriptor) VALUES (?,?) ON CONFLICT DO NOTHING",
                codeGeneration, descriptor));
    }

    @Override public String stateDescription(String codeGeneration) {
        List<String> found = transaction((t, again) -> t.rows("SELECT descriptor FROM atto_durable_state_schemas WHERE code_generation=?",
                r -> r.getString(1), codeGeneration));
        return found.isEmpty() ? null : found.get(0);
    }

    @Override public boolean bootstrap(Address a, Snapshot initial) {
        if (initial.stateVersion() != 0) throw new IllegalArgumentException("initial state version must be zero");
        byte[] state = checked(initial.encodedState());
        return transaction((t, again) -> t.change("""
                INSERT INTO atto_durable_actors
                (tenant,workflow,run,node,format_version,schema_version,code_generation,state_version,state,state_sha256)
                VALUES (?,?,?,?,?,?,?,0,?,?) ON CONFLICT DO NOTHING""",
                of(a, initial.formatVersion(), initial.stateSchemaVersion(), initial.codeGeneration(), state, digest(state))) == 1);
    }

    @Override public Activation activate(Address a) {
        return transaction((t, again) -> activateNow(t, a));
    }

    @Override public Activation activate(Address a, ShardClaim claim) {
        return transaction((t, again) -> {
            // The shard keeps its owner until this commits, so no new owner can be overtaken.
            if (!holdsNow(t, a.tenantId(), a.workflowId(), a.runId(), claim, " FOR SHARE"))
                throw new IllegalStateException("another process has shard " + claim.shard());
            Activation active = activateNow(t, a);
            t.change("""
                    INSERT INTO atto_durable_actor_claims
                      (tenant,workflow,run,node,actor_epoch,shard,owner,shard_epoch) VALUES (?,?,?,?,?,?,?,?)
                    ON CONFLICT (tenant,workflow,run,node) DO UPDATE SET
                      actor_epoch=excluded.actor_epoch, shard=excluded.shard,
                      owner=excluded.owner, shard_epoch=excluded.shard_epoch""",
                    of(a, active.epoch(), claim.shard(), claim.process(), claim.epoch()));
            return active;
        });
    }

    private record Owned(long epoch, Snapshot snapshot) { }

    private static Activation activateNow(Work t, Address a) throws SQLException {
        List<Owned> owned = t.rows("UPDATE atto_durable_actors SET active=true, epoch=epoch+1 WHERE " + KEY
                + " AND epoch < 9223372036854775807"
                + " RETURNING epoch,format_version,schema_version,code_generation,state_version,state,state_sha256", r -> {
            byte[] state = r.getBytes(6);
            if (!digest(state).equals(r.getString(7))) throw new IllegalStateException("saved state checksum mismatch");
            return new Owned(r.getLong(1), new Snapshot(r.getInt(2), r.getInt(3), r.getString(4), r.getLong(5), state));
        }, of(a));
        if (owned.isEmpty()) throw new IllegalStateException("actor not provisioned or epoch exhausted");
        List<Outbound> outbox = t.rows("SELECT intent_id,idempotency_key,payload FROM atto_durable_outbox WHERE "
                + KEY + " AND receipt_id IS NULL ORDER BY sequence",
                r -> new Outbound(r.getString(1), r.getString(2), r.getBytes(3)), of(a));
        return new Activation(owned.get(0).epoch(), owned.get(0).snapshot(), t.pending(a, -1), outbox);
    }

    @Override public List<Inbound> pullPending(Address a, long epoch, int limit) {
        if (limit < 1 || limit > MAX_PULL_BATCH) throw new IllegalArgumentException("pull limit " + limit);
        return transaction((t, again) -> {
            t.requireActive(a, epoch);
            return t.pending(a, limit);
        });
    }

    /** False for a repeat. The same ID with other contents is an error, also after the first was consumed. */
    @Override public boolean enqueue(Address a, Inbound message) {
        byte[] payload = checked(message.payload());
        String digest = digest(payload);
        boolean[] stored = {false}; // by an earlier try, perhaps
        return transaction((t, again) -> {
            if (t.stored(a) == null) throw new IllegalStateException("actor not provisioned");
            if (t.change("""
                    INSERT INTO atto_durable_inbox (tenant,workflow,run,node,delivery_id,payload,payload_sha256)
                    VALUES (?,?,?,?,?,?,?) ON CONFLICT (tenant,workflow,run,node,delivery_id) DO NOTHING""",
                    of(a, message.deliveryId(), payload, digest)) == 1) return stored[0] = true;
            if (!t.rows("SELECT payload_sha256 FROM atto_durable_inbox WHERE " + KEY + " AND delivery_id=?",
                    r -> r.getString(1), of(a, message.deliveryId())).equals(List.of(digest)))
                throw new IllegalArgumentException("delivery ID reused with other contents: " + message.deliveryId());
            return again && stored[0];
        });
    }

    @Override public long commitTurn(Turn turn) {
        Address a = turn.address();
        Snapshot next = turn.nextSnapshot();
        byte[] state = checked(next.encodedState());
        for (Outbound outbound : turn.outgoing()) checked(outbound.payload());
        return transaction((t, again) -> {
            Stored stored = t.requireActive(a, turn.epoch());
            // Only the owner with this epoch writes the state, so the earlier try has done it.
            if (again && stored.version() == next.stateVersion()) return next.stateVersion();
            if (stored.version() != turn.expectedStateVersion())
                throw new IllegalStateException("state version is " + stored.version() + ", not " + turn.expectedStateVersion());
            if (stored.format() != next.formatVersion() || stored.schema() != next.stateSchemaVersion()
                    || !stored.generation().equals(turn.convertedFrom() == null ? next.codeGeneration() : turn.convertedFrom()))
                throw new IllegalStateException("snapshot migration required");
            List<Inbound> oldest = t.pending(a, 1);
            if (oldest.isEmpty() || !oldest.get(0).deliveryId().equals(turn.consumedDeliveryId()))
                throw new IllegalStateException("not the oldest pending delivery: " + turn.consumedDeliveryId());
            t.change("UPDATE atto_durable_inbox SET consumed=true, payload='' WHERE " + KEY + " AND delivery_id=?",
                    of(a, turn.consumedDeliveryId()));
            replace(t, a, next, state);
            for (Outbound outbound : turn.outgoing()) // a repeated ID or key fails the whole turn
                t.change("""
                        INSERT INTO atto_durable_outbox (tenant,workflow,run,node,intent_id,idempotency_key,payload)
                        VALUES (?,?,?,?,?,?,?)""", of(a, outbound.intentId(), outbound.idempotencyKey(), outbound.payload()));
            return next.stateVersion();
        });
    }

    private static void replace(Work t, Address a, Snapshot next, byte[] state) throws SQLException {
        t.change("UPDATE atto_durable_actors SET state_version=?, state=?, state_sha256=?, code_generation=? WHERE " + KEY,
                next.stateVersion(), state, digest(state), next.codeGeneration(), a.tenantId(), a.workflowId(), a.runId(), a.nodeId());
    }

    @Override public void convert(Address a, long epoch, Snapshot next, String convertedFrom) {
        byte[] state = checked(next.encodedState());
        transaction((t, again) -> {
            Stored stored = t.requireActive(a, epoch);
            if (again && stored.version() == next.stateVersion()) return null;
            if (stored.version() != next.stateVersion() - 1 || !stored.generation().equals(convertedFrom)
                    || stored.format() != next.formatVersion() || stored.schema() != next.stateSchemaVersion())
                throw new IllegalStateException("the saved state is not the one that was converted");
            replace(t, a, next, state);
            return null;
        });
    }

    @Override public void hibernate(Address a, long epoch) {
        transaction((t, again) -> {
            if (again && !Objects.requireNonNull(t.stored(a)).active()) return 0;
            t.requireActive(a, epoch);
            return t.change("UPDATE atto_durable_actors SET active=false WHERE " + KEY, of(a));
        });
    }

    @Override public boolean acknowledge(Address a, long epoch, String intentId, String receiptId) {
        if (receiptId == null || receiptId.isBlank()) throw new IllegalArgumentException("receiptId must not be blank");
        return transaction((t, again) -> {
            t.requireActive(a, epoch);
            List<String> receipts = t.rows("SELECT coalesce(receipt_id,'') FROM atto_durable_outbox WHERE " + KEY + " AND intent_id=?",
                    r -> r.getString(1), of(a, intentId));
            if (receipts.isEmpty()) return false;
            if (!receipts.get(0).isEmpty()) return receiptId.equals(receipts.get(0));
            t.change("UPDATE atto_durable_outbox SET receipt_id=?, payload='' WHERE " + KEY + " AND intent_id=?",
                    receiptId, a.tenantId(), a.workflowId(), a.runId(), a.nodeId(), intentId);
            return true;
        });
    }

    /** The server's time counts, so only the difference of the two is used. */
    @Override public ReceiptPass beginReceiptPass(long now, long acceptedUntil) {
        return transaction((t, again) -> {
            t.change("INSERT INTO atto_durable_inbox_times (at_ms,sequence) SELECT " + NOW
                    + ", coalesce((SELECT max(sequence) FROM atto_durable_inbox),0) ON CONFLICT (at_ms) DO UPDATE SET sequence=excluded.sequence");
            return new ReceiptPass(0, t.rows("SELECT coalesce(max(sequence),0) FROM atto_durable_inbox_times WHERE at_ms<=" + NOW + "-?",
                    r -> r.getLong(1), now - acceptedUntil).get(0));
        });
    }

    private record Old(long sequence, String key, String id) { }

    @Override public ReceiptPass forgetReceipts(String tenantId, String workflowId, String runId, ReceiptPass pass, int limit) {
        return transaction((t, again) -> {
            long seen = t.rows("""
                    SELECT coalesce(max(sequence),0) FROM (SELECT sequence FROM atto_durable_inbox
                    WHERE sequence>? AND sequence<=? ORDER BY sequence LIMIT ?) AS batch""", r -> r.getLong(1),
                    pass.after(), pass.last(), limit).get(0);
            if (seen == 0) return null;
            // In order, so that two that do this at once do not wait for each other in a circle.
            for (Old old : t.rows("SELECT sequence,node,delivery_id FROM atto_durable_inbox WHERE sequence>? AND sequence<=? AND consumed AND "
                    + TYPE + " ORDER BY sequence FOR UPDATE", r -> new Old(r.getLong(1), r.getString(2), r.getString(3)),
                    pass.after(), seen, tenantId, workflowId, runId)) {
                // `0` comes after `/`. This may find the outputs of a message {ID}/..., which only
                // matter as long as they wait, too.
                Object[] outputs = of(new Address(tenantId, workflowId, runId, old.key()), old.id() + "/", old.id() + "0");
                String of = " FROM atto_durable_outbox WHERE " + KEY + " AND intent_id>? AND intent_id<?";
                if (!t.rows("SELECT 1" + of + " AND receipt_id IS NULL LIMIT 1", r -> true, outputs).isEmpty()) continue;
                t.change("DELETE" + of, outputs);
                t.change("DELETE FROM atto_durable_inbox WHERE sequence=?", old.sequence());
            }
            return new ReceiptPass(seen, pass.last());
        });
    }

    private record Live(String process, int shards) { }

    private record Held(String owner, long epoch) { }

    /** One process at a time, for an actor type. */
    private static void lock(Work t, String tenantId, String workflowId, String runId) throws SQLException {
        t.lock("shards " + tenantId.length() + " " + workflowId.length() + " " + tenantId + workflowId + runId);
    }

    @Override public Shares share(String tenantId, String workflowId, String runId, String process,
                                  int shards, Duration lease, List<Integer> give) {
        return transaction((t, again) -> {
            lock(t, tenantId, workflowId, runId);
            long now = t.rows("SELECT " + NOW, r -> r.getLong(1)).get(0), time = lease.toMillis();
            // A lease that ends later than it can was made before the clock was set back.
            t.change("DELETE FROM atto_durable_processes WHERE " + TYPE + " AND (until_ms<=? OR until_ms>?+lease_ms)",
                    tenantId, workflowId, runId, now, now);
            // Revoke every expired process, including shards outside a smaller
            // replacement layout. Keep epoch rows so later growth cannot replay a claim.
            // This process keeps what nobody took while it was late, so its keys go on without a new start.
            t.change("UPDATE atto_durable_shards SET owner='' WHERE " + TYPE
                    + " AND owner<>'' AND owner NOT IN (SELECT process FROM atto_durable_processes WHERE " + TYPE + ") AND NOT (owner=? AND shard<?)",
                    tenantId, workflowId, runId, tenantId, workflowId, runId, process, shards);
            t.change("""
                    INSERT INTO atto_durable_processes (tenant,workflow,run,process,shards,until_ms,lease_ms) VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT (tenant,workflow,run,process) DO UPDATE
                    SET shards=excluded.shards, until_ms=excluded.until_ms, lease_ms=excluded.lease_ms""",
                    tenantId, workflowId, runId, process, shards, now + time, time);
            List<Live> live = t.rows("SELECT process,shards FROM atto_durable_processes WHERE " + TYPE + " ORDER BY process",
                    r -> new Live(r.getString(1), r.getInt(2)), tenantId, workflowId, runId);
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
                t.change("UPDATE atto_durable_shards SET owner='' WHERE " + TYPE + " AND shard=? AND owner=?",
                        tenantId, workflowId, runId, shard, process);

            int part = shards / live.size() + (rank < shards % live.size() ? 1 : 0);
            Map<Integer, Held> held = new HashMap<>();
            t.rows("SELECT shard,owner,epoch FROM atto_durable_shards WHERE " + TYPE,
                    r -> held.put(r.getInt(1), new Held(r.getString(2), r.getLong(3))), tenantId, workflowId, runId);
            List<ShardClaim> claims = new ArrayList<>();
            held.forEach((shard, by) -> { if (by.owner().equals(process)) claims.add(new ShardClaim(process, shard, by.epoch())); });
            for (int shard = 0; shard < shards && claims.size() < part; shard++) {
                Held by = held.get(shard);
                if (by != null && names.contains(by.owner())) continue;
                long epoch = by == null ? 1 : Math.addExact(by.epoch(), 1);
                t.change("""
                        INSERT INTO atto_durable_shards (tenant,workflow,run,shard,owner,epoch) VALUES (?,?,?,?,?,?)
                        ON CONFLICT (tenant,workflow,run,shard) DO UPDATE SET owner=excluded.owner, epoch=excluded.epoch""",
                        tenantId, workflowId, runId, shard, process, epoch);
                claims.add(new ShardClaim(process, shard, epoch));
            }
            return new Shares(List.copyOf(claims), claims.stream().map(ShardClaim::shard).sorted().skip(part).toList(),
                    claims.size() < part);
        });
    }

    @Override public void leave(String tenantId, String workflowId, String runId, String process) {
        transaction((t, again) -> {
            lock(t, tenantId, workflowId, runId);
            t.change("UPDATE atto_durable_shards SET owner='' WHERE " + TYPE + " AND owner=?", tenantId, workflowId, runId, process);
            return t.change("DELETE FROM atto_durable_processes WHERE " + TYPE + " AND process=?", tenantId, workflowId, runId, process);
        });
    }

    @Override public boolean holds(String tenantId, String workflowId, String runId, ShardClaim claim) {
        return transaction((t, again) -> holdsNow(t, tenantId, workflowId, runId, claim, ""));
    }

    private static boolean holdsNow(Work t, String tenantId, String workflowId, String runId, ShardClaim claim, String lock) throws SQLException {
        return !t.rows("SELECT 1 FROM atto_durable_shards WHERE " + TYPE + " AND shard=? AND owner=? AND epoch=?" + lock, r -> true,
                tenantId, workflowId, runId, claim.shard(), claim.process(), claim.epoch()).isEmpty();
    }

    /** Another number when any transaction of the database that writes has begun or ended. */
    @Override public long changes() {
        return transaction((t, again) -> t.rows("SELECT hashtextextended(pg_current_snapshot()::text, 0)", r -> r.getLong(1))).get(0);
    }

    @Override public List<Inbound> unread(Address address) {
        return transaction((t, again) -> t.pending(address, -1));
    }

    /**
     * Messages of different keys may commit in another order than they were numbered, so the last
     * number says nothing about the ones before it. The number here is that of the oldest transaction
     * that was still running: all before it had ended, and what they stored is found below. A key may
     * be found again while a transaction of the database runs for long, which does no harm.
     */
    @Override public Arrived arrived(String tenantId, String workflowId, String runId, long after) {
        return transaction((t, again) -> {
            long running = t.rows("SELECT pg_snapshot_xmin(pg_current_snapshot())::text::bigint", r -> r.getLong(1)).get(0);
            return new Arrived(running, t.rows("SELECT DISTINCT node FROM atto_durable_inbox WHERE added>=? AND NOT consumed AND " + TYPE,
                    r -> r.getString(1), after, tenantId, workflowId, runId));
        });
    }

    @Override public List<String> unfinished(String tenantId, String workflowId, String runId) {
        return transaction((t, again) -> t.rows("SELECT node FROM atto_durable_inbox WHERE " + TYPE + " AND NOT consumed UNION "
                + "SELECT node FROM atto_durable_outbox WHERE " + TYPE + " AND receipt_id IS NULL", r -> r.getString(1),
                tenantId, workflowId, runId, tenantId, workflowId, runId));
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
}
