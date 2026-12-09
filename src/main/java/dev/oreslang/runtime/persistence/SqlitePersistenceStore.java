package dev.oreslang.runtime.persistence;

import java.nio.file.Path;
import java.text.Normalizer;
import java.sql.*;
import java.util.*;
import dev.oreslang.runtime.persistence.BatchPersistenceSidecar.*;

/**
 * SQLite WAL/FULL durable Store. JDBC driver is supplied by the opt-in host profile.
 * Trusted host only; never accepts a database path or activation grant from guest actors.
 * Blocks the calling worker and MUST NOT be invoked on an actor execution carrier.
 */
public final class SqlitePersistenceStore implements Store, AutoCloseable {
    public record Event(long version, int schemaVersion, byte[] payload) {
        public Event { payload = payload.clone(); }
        @Override public byte[] payload() { return payload.clone(); }
    }
    public record Recovery(long version, long snapshotVersion, int snapshotSchema,
                           byte[] snapshot, List<Event> events) {
        public Recovery { snapshot = snapshot.clone(); events = List.copyOf(events); }
        @Override public byte[] snapshot() { return snapshot.clone(); }
    }
    private final Connection db;
    private boolean closed;
    public SqlitePersistenceStore(Path trustedDatabasePath) throws SQLException {
        Objects.requireNonNull(trustedDatabasePath);
        if (!trustedDatabasePath.isAbsolute() || trustedDatabasePath.toString().contains("\0"))
            throw new IllegalArgumentException("expected trusted absolute database path");
        db = DriverManager.getConnection("jdbc:sqlite:" + trustedDatabasePath);
        try {
            execute("PRAGMA busy_timeout=5000");
            try (Statement mode=db.createStatement(); ResultSet r=mode.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!r.next() || !"wal".equalsIgnoreCase(r.getString(1))) throw new SQLException("WAL unavailable");
            }
            execute("PRAGMA synchronous=FULL");
            execute("CREATE TABLE IF NOT EXISTS fences(tenant TEXT NOT NULL, actor TEXT NOT NULL, epoch INTEGER NOT NULL, PRIMARY KEY(tenant,actor))");
            execute("CREATE TABLE IF NOT EXISTS state(tenant TEXT NOT NULL, actor TEXT NOT NULL, slot TEXT NOT NULL, version INTEGER NOT NULL, snapshot_version INTEGER NOT NULL DEFAULT 0, snapshot_schema INTEGER NOT NULL DEFAULT 0, snapshot BLOB, PRIMARY KEY(tenant,actor,slot))");
            execute("CREATE TABLE IF NOT EXISTS ops(tenant TEXT NOT NULL, actor TEXT NOT NULL, slot TEXT NOT NULL, op TEXT NOT NULL, epoch INTEGER NOT NULL, expected INTEGER NOT NULL, kind INTEGER NOT NULL, schema INTEGER NOT NULL, payload BLOB NOT NULL, version INTEGER NOT NULL, PRIMARY KEY(tenant,actor,slot,op))");
            execute("CREATE TABLE IF NOT EXISTS events(tenant TEXT NOT NULL, actor TEXT NOT NULL, slot TEXT NOT NULL, version INTEGER NOT NULL, schema INTEGER NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(tenant,actor,slot,version))");
            execute("CREATE INDEX IF NOT EXISTS ops_replay_version ON ops(tenant,actor,slot,version)");
        } catch (SQLException e) { db.close(); throw e; }
    }
    private void execute(String sql) throws SQLException { try (Statement q=db.createStatement()) { q.execute(sql); } }
    private void begin() throws SQLException { execute("BEGIN IMMEDIATE"); }
    private void commitTransaction() throws SQLException { execute("COMMIT"); }
    private void rollback() { try { execute("ROLLBACK"); } catch (SQLException ignored) { /* outcome unknown */ } }
    private void checkOpen() { if (closed) throw new IllegalStateException("store closed"); }
    private static void checkId(String s) {
        if (s == null || s.isBlank()
                || s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 128
                || !Normalizer.isNormalized(s, Normalizer.Form.NFC)
                || s.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                        || (cp >= 0xD800 && cp <= 0xDFFF)))
            throw new IllegalArgumentException("invalid id");
    }
    private static void bindKey(PreparedStatement q, Identity id) throws SQLException {
        q.setString(1,id.tenant());q.setString(2,id.actor());q.setString(3,id.state());
    }
    private long epoch(Identity id) throws SQLException {
        try (PreparedStatement q=db.prepareStatement("SELECT epoch FROM fences WHERE tenant=? AND actor=?")) {
            q.setString(1,id.tenant());q.setString(2,id.actor());
            try(ResultSet r=q.executeQuery()) {return r.next()?r.getLong(1):0;}
        }
    }
    private long version(Identity id) throws SQLException {
        try(PreparedStatement q=db.prepareStatement("SELECT version,typeof(version) FROM state WHERE tenant=? AND actor=? AND slot=?")) {
            bindKey(q,id);
            try(ResultSet r=q.executeQuery()){
                if(!r.next())return 0;
                long head=r.getLong(1);
                if(!"integer".equals(r.getString(2)) || head<0 || r.next())
                    throw new SQLException("INCOMPLETE_ACTOR_JOURNAL");
                return head;
            }
        }
    }
    // Caller holds the same explicit SQLite transaction as the protected operation.
    private void requireJournalWithinHead(Identity id,long version) throws SQLException {
        // A missing head must not manufacture a fresh actor when durable
        // operation or event evidence survives. Also reject evidence beyond
        // the recovered head, including malformed versions hidden by replay filters.
        try (PreparedStatement q=db.prepareStatement("SELECT EXISTS(SELECT 1 FROM ops WHERE tenant=? AND actor=? AND slot=? AND (typeof(version)<>'integer' OR version<1 OR version>?)), EXISTS(SELECT 1 FROM events WHERE tenant=? AND actor=? AND slot=? AND (typeof(version)<>'integer' OR version<1 OR version>?))")) {
            bindKey(q,id);q.setLong(4,version);
            q.setString(5,id.tenant());q.setString(6,id.actor());q.setString(7,id.state());q.setLong(8,version);
            try(ResultSet r=q.executeQuery()){
                if(!r.next() || r.getInt(1)!=0 || r.getInt(2)!=0)
                    throw new SQLException("INCOMPLETE_ACTOR_JOURNAL");
            }
        }
    }
    @Override public synchronized void grantEpoch(String tenant,String actor,long newEpoch) {
        checkOpen();checkId(tenant);checkId(actor);
        if(newEpoch<=0)throw new IllegalArgumentException("invalid epoch");
        try {
            begin();
            long current=epoch(new Identity(tenant,actor,"main"));
            if(newEpoch<current)throw new IllegalArgumentException("STALE_EPOCH");
            try(PreparedStatement q=db.prepareStatement("INSERT INTO fences VALUES(?,?,?) ON CONFLICT(tenant,actor) DO UPDATE SET epoch=excluded.epoch")) {
                q.setString(1,tenant);q.setString(2,actor);q.setLong(3,newEpoch);q.executeUpdate();
            }
            commitTransaction();
        } catch (Exception error) {
            rollback();
            if(error instanceof RuntimeException r)throw r;
            throw new IllegalStateException("epoch grant outcome unknown",error);
        }
    }
    @Override public synchronized List<Result> commit(List<Write> batch) throws SQLException {
        checkOpen();Objects.requireNonNull(batch);
        List<Result> out=new ArrayList<>(batch.size());
        begin();
        try {
            for(Write w:batch) {
                Objects.requireNonNull(w); Identity id=w.id();
                checkId(id.tenant());checkId(id.actor());checkId(id.state());checkId(w.operationId());
                if(w.expectedVersion()==Long.MAX_VALUE || w.ownedPayload().length>1048576)
                    throw new IllegalArgumentException("invalid persistence version/payload");
                if(epoch(id)!=w.epoch()) {
                    out.add(new Result(w.operationId(),Status.STALE_EPOCH,-1,false));continue;
                }
                long before=version(id);
                requireJournalWithinHead(id,before);
                boolean seen;
                try(PreparedStatement q=db.prepareStatement("SELECT 1 FROM ops WHERE tenant=? AND actor=? AND slot=? AND op=?")) {
                    bindKey(q,id);q.setString(4,w.operationId());
                    try(ResultSet r=q.executeQuery()){seen=r.next();}
                }
                if(seen){
                    long prior=w.expectedVersion()+1;
                    boolean same=matchesOperation(w,prior);
                    if(same && (prior>before || !matchesStoredEffect(w,prior)))
                        throw new SQLException("UNVERIFIABLE_ACTOR_EFFECT");
                    out.add(new Result(w.operationId(),same?Status.DUPLICATE:Status.OP_ID_CONFLICT,
                            same?prior:-1,false));
                    continue;
                }
                if(before!=w.expectedVersion()){
                    out.add(new Result(w.operationId(),Status.VERSION_CONFLICT,before,false));continue;
                }
                long next=before+1;
                try(PreparedStatement q=db.prepareStatement("INSERT INTO state(tenant,actor,slot,version,snapshot_version,snapshot_schema,snapshot) VALUES(?,?,?,?,?,?,?) ON CONFLICT(tenant,actor,slot) DO UPDATE SET version=excluded.version,snapshot_version=CASE WHEN ?=1 THEN excluded.snapshot_version ELSE state.snapshot_version END,snapshot_schema=CASE WHEN ?=1 THEN excluded.snapshot_schema ELSE state.snapshot_schema END,snapshot=CASE WHEN ?=1 THEN excluded.snapshot ELSE state.snapshot END")) {
                    bindKey(q,id);q.setLong(4,next);q.setLong(5,w.kind()==Kind.SNAPSHOT?next:0);q.setInt(6,w.kind()==Kind.SNAPSHOT?w.schemaVersion():0);
                    if(w.kind()==Kind.SNAPSHOT)q.setBytes(7,w.ownedPayload());else q.setNull(7,java.sql.Types.BLOB);
                    int isSnapshot=w.kind()==Kind.SNAPSHOT?1:0;
                    q.setInt(8,isSnapshot);q.setInt(9,isSnapshot);q.setInt(10,isSnapshot);q.executeUpdate();
                }
                if(w.kind()==Kind.EVENT) {
                    try(PreparedStatement q=db.prepareStatement("INSERT INTO events VALUES(?,?,?,?,?,?)")) {
                        bindKey(q,id);q.setLong(4,next);q.setInt(5,w.schemaVersion());q.setBytes(6,w.ownedPayload());q.executeUpdate();
                    }
                }
                try(PreparedStatement q=db.prepareStatement("INSERT INTO ops VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                    bindKey(q,id);q.setString(4,w.operationId());q.setLong(5,w.epoch());q.setLong(6,w.expectedVersion());
                    q.setInt(7,w.kind()==Kind.SNAPSHOT?1:2);q.setInt(8,w.schemaVersion());
                    q.setBytes(9,w.ownedPayload());q.setLong(10,next);q.executeUpdate();
                }
                out.add(new Result(w.operationId(),Status.COMMITTED,next,false));
            }
            commitTransaction();
            return out.stream().map(r -> new Result(r.operationId(),r.status(),r.version(),
                r.status()==Status.COMMITTED || r.status()==Status.DUPLICATE)).toList();
        } catch(Exception error) {
            rollback();
            if(error instanceof SQLException sql)throw sql;
            if(error instanceof RuntimeException runtime)throw runtime;
            throw new SQLException("unexpected storage failure",error);
        }
    }
    // Called inside the same transaction as admission or proof.
    private boolean matchesOperation(Write w,long committedVersion) throws SQLException {
        try(PreparedStatement q=db.prepareStatement("SELECT COUNT(*), COALESCE(SUM(CASE WHEN typeof(op)='text' AND typeof(epoch)='integer' AND epoch=? AND typeof(expected)='integer' AND expected=? AND typeof(kind)='integer' AND kind=? AND typeof(schema)='integer' AND schema=? AND typeof(payload)='blob' AND payload=? AND typeof(version)='integer' AND version=? THEN 1 ELSE 0 END),0) FROM ops WHERE tenant=? AND actor=? AND slot=? AND op=?")){
            q.setLong(1,w.epoch());q.setLong(2,w.expectedVersion());
            q.setInt(3,w.kind()==Kind.SNAPSHOT?1:2);q.setInt(4,w.schemaVersion());
            q.setBytes(5,w.ownedPayload());q.setLong(6,committedVersion);
            q.setString(7,w.id().tenant());q.setString(8,w.id().actor());
            q.setString(9,w.id().state());q.setString(10,w.operationId());
            try(ResultSet r=q.executeQuery()){
                if(!r.next() || r.getLong(1)!=1 || r.getLong(2)!=1)return false;
            }
        }
        try(PreparedStatement q=db.prepareStatement("SELECT COUNT(*) FROM ops WHERE tenant=? AND actor=? AND slot=? AND version=?")){
            bindKey(q,w.id());q.setLong(4,committedVersion);
            try(ResultSet r=q.executeQuery()){return r.next() && r.getLong(1)==1;}
        }
    }
    private boolean matchesStoredEffect(Write w,long committedVersion) throws SQLException {
        // A superseded snapshot can receive a historical receipt only if
        // the active snapshot has independent, canonical ledger evidence.
        if(w.kind()==Kind.SNAPSHOT){
            try(PreparedStatement q=db.prepareStatement("SELECT COUNT(*) FROM state s WHERE s.tenant=? AND s.actor=? AND s.slot=? AND typeof(s.version)='integer' AND typeof(s.snapshot_version)='integer' AND s.snapshot_version>=? AND s.snapshot_version<=s.version AND typeof(s.snapshot_schema)='integer' AND s.snapshot_schema BETWEEN 1 AND 2147483647 AND typeof(s.snapshot)='blob' AND length(s.snapshot)<=1048576 AND (SELECT COUNT(*) FROM ops o WHERE o.tenant=s.tenant AND o.actor=s.actor AND o.slot=s.slot AND o.version=s.snapshot_version)=1 AND EXISTS(SELECT 1 FROM ops o WHERE o.tenant=s.tenant AND o.actor=s.actor AND o.slot=s.slot AND o.version=s.snapshot_version AND typeof(o.version)='integer' AND typeof(o.epoch)='integer' AND o.epoch>0 AND typeof(o.expected)='integer' AND o.expected=s.snapshot_version-1 AND typeof(o.kind)='integer' AND o.kind=1 AND typeof(o.schema)='integer' AND o.schema=s.snapshot_schema AND typeof(o.payload)='blob' AND o.payload=s.snapshot) AND NOT EXISTS(SELECT 1 FROM events e WHERE e.tenant=s.tenant AND e.actor=s.actor AND e.slot=s.slot AND (e.version=s.snapshot_version OR e.version=?))")){
                bindKey(q,w.id());q.setLong(4,committedVersion);q.setLong(5,committedVersion);
                try(ResultSet r=q.executeQuery()){return r.next() && r.getLong(1)==1;}
            }
        }
        try(PreparedStatement q=db.prepareStatement("SELECT COUNT(*), COALESCE(SUM(CASE WHEN typeof(version)='integer' AND typeof(schema)='integer' AND schema=? AND typeof(payload)='blob' AND payload=? THEN 1 ELSE 0 END),0) FROM events WHERE tenant=? AND actor=? AND slot=? AND version=?")){
            q.setInt(1,w.schemaVersion());q.setBytes(2,w.ownedPayload());
            q.setString(3,w.id().tenant());q.setString(4,w.id().actor());
            q.setString(5,w.id().state());q.setLong(6,committedVersion);
            try(ResultSet r=q.executeQuery()){return r.next() && r.getLong(1)==1 && r.getLong(2)==1;}
        }
    }
    /**
     * Called only by the trusted batch writer after commit(). The receipt
     * alone never authorizes state publication. A short SQLite IMMEDIATE
     * transaction serializes the current epoch fence and durable operation
     * record against competing epoch grants and writes.
     */
    @Override public synchronized boolean verifyDurableCommit(Write write, Result receipt)
            throws SQLException {
        checkOpen();
        Objects.requireNonNull(write);
        Objects.requireNonNull(receipt);
        Identity id = write.id();
        checkId(id.tenant());
        checkId(id.actor());
        checkId(id.state());
        checkId(write.operationId());
        if (!receipt.durable()
                || (receipt.status() != Status.COMMITTED && receipt.status() != Status.DUPLICATE)
                || !receipt.operationId().equals(write.operationId())
                || write.expectedVersion() == Long.MAX_VALUE
                || receipt.version() != write.expectedVersion() + 1L) return false;
        // The JDBC blocking path is restricted to the trusted storage worker.
        begin();
        try {
            boolean valid = false;
            if (epoch(id) == write.epoch()) {
                long head=version(id);
                requireJournalWithinHead(id,head);
                valid=receipt.version()<=head && matchesOperation(write,receipt.version())
                        && matchesStoredEffect(write,receipt.version());
            }
            commitTransaction();
            return valid;
        } catch (Exception error) {
            rollback();
            if (error instanceof SQLException sql) throw sql;
            if (error instanceof RuntimeException runtime) throw runtime;
            throw new SQLException("durable operation proof unavailable",error);
        }
    }
    /**
     * Activation-scoped restore. A short SQLite IMMEDIATE transaction
     * serializes fence validation and recovered state reads against competing
     * writers; no connection can rotate epoch between the fence and journal
     * reads. A trusted host may still use load() for inspection; actor
     * reactivation must use this fenced entry point instead.
     */
    public synchronized Recovery loadFenced(Identity id, long trustedEpoch) throws SQLException {
        checkOpen();
        Objects.requireNonNull(id);
        if (trustedEpoch <= 0) throw new IllegalArgumentException("invalid restore epoch");
        begin();
        try {
            if (epoch(id) != trustedEpoch) throw new SecurityException("STALE_EPOCH");
            Recovery restored = readRestoreWithinCurrentTransaction(id);
            commitTransaction();
            return restored;
        } catch (Exception failure) {
            rollback();
            if (failure instanceof SQLException sql) throw sql;
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new SQLException("restore outcome unknown", failure);
        }
    }
    /** Privileged host inspection; read state/head and events from ONE snapshot. */
    public synchronized Recovery load(Identity id) throws SQLException {
        checkOpen();Objects.requireNonNull(id);
        checkId(id.tenant());checkId(id.actor());checkId(id.state());
        execute("BEGIN");
        try {
            Recovery restored = readRestoreWithinCurrentTransaction(id);
            commitTransaction();
            return restored;
        } catch (SQLException | RuntimeException failure) {
            rollback(); throw failure;
        }
    }

    /** Called only while the owning Connection is inside an explicit read transaction. */
    private Recovery readRestoreWithinCurrentTransaction(Identity id) throws SQLException {
        long version=0, snapshotVersion=0;int snapshotSchema=0;byte[] snapshot=new byte[0];
        try(PreparedStatement q=db.prepareStatement("SELECT s.version,s.snapshot_version,s.snapshot_schema,length(s.snapshot),CASE WHEN length(s.snapshot)=0 THEN zeroblob(0) ELSE substr(s.snapshot,1,1048577) END,typeof(s.version),typeof(s.snapshot_version),typeof(s.snapshot_schema),typeof(s.snapshot), (SELECT COUNT(*) FROM ops o WHERE o.tenant=s.tenant AND o.actor=s.actor AND o.slot=s.slot AND o.version=s.snapshot_version), (SELECT COUNT(*) FROM ops o WHERE o.tenant=s.tenant AND o.actor=s.actor AND o.slot=s.slot AND o.version=s.snapshot_version AND typeof(o.version)='integer' AND typeof(o.epoch)='integer' AND o.epoch>0 AND typeof(o.expected)='integer' AND o.expected=s.snapshot_version-1 AND typeof(o.kind)='integer' AND o.kind=1 AND typeof(o.schema)='integer' AND o.schema=s.snapshot_schema AND typeof(o.payload)='blob' AND o.payload=s.snapshot) FROM state s WHERE s.tenant=? AND s.actor=? AND s.slot=?")) {
            bindKey(q,id);
            try(ResultSet r=q.executeQuery()){
                if(r.next()){
                    version=r.getLong(1);snapshotVersion=r.getLong(2);
                    long schemaValue=r.getLong(3);
                    if (!"integer".equals(r.getString(6)) || !"integer".equals(r.getString(7))
                            || !"integer".equals(r.getString(8)) || schemaValue<0 || schemaValue>Integer.MAX_VALUE)
                        throw new SQLException("INVALID_ACTOR_SNAPSHOT");
                    snapshotSchema=(int)schemaValue;
                    long bytesLength=r.getLong(4);
                    if(bytesLength>1048576 || bytesLength<0)throw new SQLException("INVALID_ACTOR_SNAPSHOT");
                    if(snapshotVersion>0 && (!"blob".equals(r.getString(9)) || r.getLong(10)!=1 || r.getLong(11)!=1))
                        throw new SQLException("INVALID_ACTOR_SNAPSHOT_PROOF");
                    if(snapshotVersion==0 && !"null".equals(r.getString(9)))
                        throw new SQLException("INVALID_ACTOR_SNAPSHOT");
                    byte[] bytes=r.getBytes(5);
                    if(version<0 || snapshotVersion<0 || snapshotVersion>version || snapshotSchema<0 ||
                       (snapshotVersion>0 && (snapshotSchema==0 || bytes==null)) ||
                       (snapshotVersion==0 && (snapshotSchema!=0 || bytes!=null)) ||
                       (bytes!=null && bytes.length>1048576))
                        throw new SQLException("INVALID_ACTOR_SNAPSHOT");
                    if(bytes!=null){
                        if(bytes.length!=bytesLength)throw new SQLException("INVALID_ACTOR_SNAPSHOT");
                        snapshot=bytes;
                    }
                    if(r.next())throw new SQLException("INVALID_ACTOR_SNAPSHOT_DUPLICATE");
                }
            }
        }
        requireJournalWithinHead(id,version);
        List<Event> events=new ArrayList<>();
        try(PreparedStatement q=db.prepareStatement("SELECT e.version,e.schema,length(e.payload),CASE WHEN length(e.payload)=0 THEN zeroblob(0) ELSE substr(e.payload,1,1048577) END, (SELECT COUNT(*) FROM ops o WHERE o.tenant=e.tenant AND o.actor=e.actor AND o.slot=e.slot AND o.version=e.version), (SELECT COUNT(*) FROM ops o WHERE o.tenant=e.tenant AND o.actor=e.actor AND o.slot=e.slot AND o.version=e.version AND typeof(o.version)='integer' AND typeof(o.epoch)='integer' AND o.epoch>0 AND typeof(o.expected)='integer' AND o.expected=e.version-1 AND typeof(o.kind)='integer' AND o.kind=2 AND typeof(o.schema)='integer' AND o.schema=e.schema AND typeof(o.payload)='blob' AND o.payload=e.payload), typeof(e.version),typeof(e.schema),typeof(e.payload) FROM events e WHERE e.tenant=? AND e.actor=? AND e.slot=? AND e.version>? ORDER BY e.version ASC")){
            bindKey(q,id);q.setLong(4,snapshotVersion);
            try(ResultSet r=q.executeQuery()){
                long expected=snapshotVersion;
                long replayBytes=0;
                while(r.next()){
                    long next=r.getLong(1);
                    long schemaValue=r.getLong(2);
                    long eventLength=r.getLong(3);
                    if(eventLength<0 || eventLength>1048576 || eventLength>16777216L-replayBytes)
                        throw new SQLException("ACTOR_EVENT_REPLAY_BYTES_LIMIT");
                    if(expected==Long.MAX_VALUE || next!=expected+1)
                        throw new SQLException("INCOMPLETE_ACTOR_JOURNAL");
                    if (r.getLong(5)!=1 || r.getLong(6)!=1 || !"integer".equals(r.getString(7))
                            || !"integer".equals(r.getString(8)) || !"blob".equals(r.getString(9))
                            || schemaValue<=0 || schemaValue>Integer.MAX_VALUE)
                        throw new SQLException("UNVERIFIABLE_ACTOR_EVENT");
                    int eventSchema=(int)schemaValue;
                    if(expected==Long.MAX_VALUE || next!=expected+1 || eventSchema<=0)
                        throw new SQLException("INCOMPLETE_ACTOR_JOURNAL");
                    byte[] payload=r.getBytes(4);
                    if(payload==null || payload.length!=eventLength)throw new SQLException("INVALID_ACTOR_EVENT_LENGTH");
                    if(payload.length>1048576 || payload.length>16777216L-replayBytes)
                        throw new SQLException("ACTOR_EVENT_REPLAY_BYTES_LIMIT");
                    replayBytes+=payload.length;
                    events.add(new Event(next,eventSchema,payload));
                    if(events.size()>10000)throw new SQLException("ACTOR_JOURNAL_REPLAY_LIMIT");
                    expected=next;
                }
            }
        }
        if(version<0 || snapshotVersion<0 || snapshotVersion>version ||
           (snapshotVersion>0 && snapshotSchema<=0) ||
           version - snapshotVersion != events.size())
            throw new SQLException("INCOMPLETE_ACTOR_JOURNAL");
        return new Recovery(version,snapshotVersion,snapshotSchema,snapshot,events);
    }
    @Override public synchronized void close() throws SQLException { if(!closed){closed=true;db.close();} }
}
