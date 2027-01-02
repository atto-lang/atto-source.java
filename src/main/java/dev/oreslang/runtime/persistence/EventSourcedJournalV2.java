package dev.oreslang.runtime.persistence;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The journal of atto-eventlog.rs in one SQLite file on a local disk. Every Atto
 * compiler and the Rust journal can use the same file. The rules are in "Event-sourced
 * actor storage v2" in atto-spec. Do not change what this class writes.
 *
 * This is trusted host code. All methods block except async(), which runs work on the
 * store's only thread. Actors use that one.
 */
public class EventSourcedJournalV2 implements AutoCloseable {
    /** Bytes in one append, and in one event, effect, reply or saved state. */
    static final int MAX_BYTES = 1 << 20, MAX_ITEM = 64 << 10;
    /** Events, or effects, in one append. */
    static final int MAX_EVENTS = 256;
    /** Actors in one transaction. */
    static final int MAX_STREAMS = 64;
    /** One read returns no more than this, and the event that reaches the limit. */
    static final int MAX_PAGE_EVENTS = 1024, MAX_PAGE_BYTES = 8 << 20;
    /** The form of a saved state. */
    static final int SNAPSHOT_SCHEMA = 1;
    private static final int COMMIT_ATTEMPTS = 3;
    private static final int MAX_NAME_BYTES = 128;
    private static final int SQLITE_BUSY = 5;

    /** The user_version of a file that is one of several journals. */
    private static final int SEVERAL = 16;
    /** Older files do not have these. */
    private static final List<String> LATER = List.of(
        "CREATE TABLE IF NOT EXISTS snapshots( stream BLOB PRIMARY KEY REFERENCES streams(id), sequence INTEGER NOT NULL, epoch INTEGER NOT NULL, schema INTEGER NOT NULL, state BLOB NOT NULL, digest BLOB NOT NULL ) WITHOUT ROWID",
        "CREATE TABLE IF NOT EXISTS prepared( stream BLOB PRIMARY KEY REFERENCES streams(id), operation TEXT NOT NULL, request BLOB NOT NULL, expected INTEGER NOT NULL, home BLOB NOT NULL, change BLOB NOT NULL, digest BLOB NOT NULL ) WITHOUT ROWID",
        "CREATE TRIGGER IF NOT EXISTS prepared_streams_wait BEFORE UPDATE OF head ON streams WHEN NEW.head<>OLD.head AND EXISTS(SELECT 1 FROM prepared WHERE stream=NEW.id) BEGIN SELECT RAISE(ABORT,'the stream waits for a transaction'); END");
    private static final List<String> SCHEMA = List.of(
        "CREATE TABLE streams( id BLOB PRIMARY KEY, epoch INTEGER NOT NULL, head INTEGER NOT NULL, digest BLOB NOT NULL ) WITHOUT ROWID",
        "CREATE TABLE events( stream BLOB NOT NULL REFERENCES streams(id), sequence INTEGER NOT NULL, epoch INTEGER NOT NULL, operation TEXT NOT NULL, kind INTEGER NOT NULL, schema INTEGER NOT NULL, payload BLOB NOT NULL, digest BLOB NOT NULL, PRIMARY KEY(stream,sequence))",
        "CREATE TABLE operations( stream BLOB NOT NULL REFERENCES streams(id), operation TEXT NOT NULL, request BLOB NOT NULL, head INTEGER NOT NULL, events INTEGER NOT NULL, reply BLOB NOT NULL, PRIMARY KEY(stream,operation))",
        "CREATE TABLE outbox( entry INTEGER PRIMARY KEY AUTOINCREMENT, stream BLOB NOT NULL, operation TEXT NOT NULL, position INTEGER NOT NULL, payload BLOB NOT NULL, delivered INTEGER NOT NULL DEFAULT 0, UNIQUE(stream,operation,position), FOREIGN KEY(stream,operation) REFERENCES operations(stream,operation))",
        "CREATE INDEX outbox_pending ON outbox(stream,entry) WHERE delivered=0",
        "CREATE TRIGGER events_no_update BEFORE UPDATE ON events BEGIN SELECT RAISE(ABORT,'events are append-only'); END",
        "CREATE TRIGGER events_no_delete BEFORE DELETE ON events BEGIN SELECT RAISE(ABORT,'events are append-only'); END",
        "CREATE TRIGGER operations_no_update BEFORE UPDATE ON operations BEGIN SELECT RAISE(ABORT,'receipts are permanent'); END",
        "CREATE TRIGGER operations_no_delete BEFORE DELETE ON operations BEGIN SELECT RAISE(ABORT,'receipts are permanent'); END");

    /** The message is a code such as STALE_EPOCH. */
    public static final class JournalError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** True if the command can be on disk although there is an error. */
        final boolean unknown;
        /** Which part of appendAll() has the problem, or -1 if it is not one of them. */
        final int part;
        JournalError(String code, boolean unknown, Throwable cause) { this(code, unknown, cause, -1); }
        private JournalError(String code, boolean unknown, Throwable cause, int part) {
            super(code, cause);
            this.unknown = unknown;
            this.part = part;
        }
        JournalError(String code) { this(code, false, null); }
        JournalError(String code, Throwable cause) { this(code, false, cause); }
    }

    /** Kind 0 declares a type. Otherwise it is the enum case, counted from 1. */
    record Event(int kind, int schema, byte[] payload) {}
    record Snapshot(long version, int schema, byte[] state) {}
    /** The snapshot is null if there is none. */
    record Taken(long epoch, long head, Snapshot snapshot) {}
    /** Events in order. The head is the newest version, so ask again until they reach it. */
    record Page(long head, List<Event> events) {}
    /** The stored answer to one command, and the version after it. */
    record Receipt(long version, byte[] reply, boolean duplicate) {}
    /** An effect that no receiver has confirmed. */
    record Pending(long entry, String operation, long position, byte[] payload) {}
    /**
     * Everything to store about one command. It was decided against the expected
     * version. The snapshot is the state after it, or null.
     */
    record Append(String operation, byte[] request, long expected, List<Event> events, byte[] reply,
                  List<byte[]> outbox, byte[] snapshot) {
        boolean fits() {
            List<byte[]> items = new ArrayList<>(outbox);
            for (Event event : events) items.add(event.payload());
            items.add(request);
            items.add(reply);
            return events.size() <= MAX_EVENTS && outbox.size() <= MAX_EVENTS
                && items.stream().allMatch(item -> item.length <= MAX_ITEM)
                && items.stream().mapToLong(item -> item.length).sum() <= MAX_BYTES;
        }
    }

    /** What a transaction stores for one of its actors. */
    record Part(byte[] stream, long epoch, Append append) {
        /** The limits of one append hold for all parts together. */
        static boolean fit(List<Part> parts) {
            long events = 0, effects = 0, bytes = parts.get(0).append().request().length;
            for (Part part : parts) {
                Append append = part.append();
                if (!append.fits()) return false;
                events += append.events().size();
                effects += append.outbox().size();
                bytes += append.reply().length;
                for (Event event : append.events()) bytes += event.payload().length;
                for (byte[] item : append.outbox()) bytes += item.length;
            }
            return events <= MAX_EVENTS && effects <= MAX_EVENTS && bytes <= MAX_BYTES;
        }
    }

    /** A transaction over actors in different journals. It has this name in all of them. */
    record TransactionName(String operation, byte[] request) {
        static TransactionName of(String operation, byte[] request) { return new TransactionName(operation, requestDigest(request)); }
        boolean same(TransactionName other) { return operation.equals(other.operation()) && Arrays.equals(request, other.request()); }
    }
    enum Decision { NONE, COMMITTED, CANCELLED }
    /** The receipt is null without a decision. */
    record Settled(Decision decision, Receipt receipt) {}
    /** What a stream waits for, and where the decision is. */
    record InDoubt(TransactionName name, byte[] home) {}
    private record Promised(TransactionName name, byte[] home, Append change) {}

    private interface Work<T> { T run() throws SQLException; }
    private record Head(long epoch, long version, byte[] digest) {}

    private final String tenant;
    private final Connection db;
    private final ScheduledThreadPoolExecutor worker;
    private final boolean ownsWorker;
    /** True inside of together(). */
    private boolean grouped;

    /**
     * The path and the tenant must come from the host, never from a guest. This refuses a
     * file that is one of several journals.
     */
    public EventSourcedJournalV2(Path file, String tenant) { this(file, tenant, null, false); }

    /** One of several journals. They all use the thread of the first one, which is null for that one. */
    EventSourcedJournalV2(Path file, String tenant, EventSourcedJournalV2 first) { this(file, tenant, first, true); }

    private EventSourcedJournalV2(Path file, String tenant, EventSourcedJournalV2 first, boolean several) {
        this.tenant = checkName(tenant);
        if (!file.isAbsolute() || file.toString().indexOf('\0') >= 0) throw new JournalError("INVALID_PATH");
        try { db = DriverManager.getConnection("jdbc:sqlite:" + file); }
        catch (SQLException error) { throw new JournalError("SQLITE_OPEN_FAILED", error); }
        try {
            // On macOS, only fullfsync makes the drive write out its own cache.
            for (String sql : List.of("PRAGMA busy_timeout=5000", "PRAGMA synchronous=FULL",
                    "PRAGMA fullfsync=ON", "PRAGMA foreign_keys=ON")) execute(sql);
            useLog();
            if (number("SELECT journal_mode='wal' FROM pragma_journal_mode") != 1 || number("PRAGMA synchronous") != 2
                    || number("PRAGMA fullfsync") != 1) throw new JournalError("SQLITE_NOT_DURABLE");
            write(() -> {
                long format = number("PRAGMA user_version"), tables = number("SELECT count(*) FROM sqlite_master");
                if (format == 0 && tables == 0) {
                    for (String sql : SCHEMA) execute(sql);
                    execute("PRAGMA user_version=1");
                } else if (format == SEVERAL && tables != 0) {
                    if (!several) throw new JournalError("ONE_OF_SEVERAL_JOURNALS");
                } else if (format != 1 || tables == 0) throw new JournalError("NOT_A_JOURNAL");
                for (String sql : LATER) execute(sql);
                return null;
            });
        } catch (SQLException | RuntimeException error) {
            try { db.close(); } catch (SQLException second) { error.addSuppressed(second); }
            throw error instanceof JournalError known ? known : new JournalError("SQLITE_FAILURE", error);
        }
        ownsWorker = first == null;
        worker = first != null ? first.worker : new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "atto-journal");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** SQLite does not wait here while another program switches the same new file, whatever the timeout says. */
    private void useLog() throws SQLException {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);;) {
            try { execute("PRAGMA journal_mode=WAL"); return; }
            catch (SQLException error) {
                if ((error.getErrorCode() & 0xFF) != SQLITE_BUSY || System.nanoTime() > end) throw error;
                try { Thread.sleep(5); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); throw error; }
            }
        }
    }

    /** Runs work on the store's thread. Each actor asks for one thing at a time, so the queue stays short. */
    <T> CompletionStage<T> async(Callable<T> work) { return async(work, 0); }

    /** Runs work again and again, until close(). It must not throw. */
    void every(long milliseconds, Runnable work) { worker.scheduleWithFixedDelay(work, 0, milliseconds, TimeUnit.MILLISECONDS); }

    /** The same after a pause, so nothing else needs a thread to wait. */
    void later(long milliseconds, Runnable work) { async(() -> { work.run(); return null; }, milliseconds); }

    private <T> CompletionStage<T> async(Callable<T> work, long milliseconds) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try { return work.call(); }
                catch (Exception error) { throw new CompletionException(error); }
            }, milliseconds == 0 ? worker : task -> worker.schedule(task, milliseconds, TimeUnit.MILLISECONDS));
        } catch (RejectedExecutionException closed) { return CompletableFuture.failedFuture(new JournalError("CLOSED")); }
    }

    /** Finishes the work that was accepted. Of several journals, close the first one first. */
    @Override public void close() {
        if (ownsWorker) {
            worker.shutdown();
            try { if (!worker.awaitTermination(15, TimeUnit.SECONDS)) worker.shutdownNow(); }
            catch (InterruptedException error) {
                worker.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            try { db.close(); } catch (SQLException error) { throw new JournalError("SQLITE_FAILURE", error); }
        }
    }

    /** The stored ID of an actor. The type is its name, a dot and its state field. */
    byte[] stream(String namespace, String actorType, String key) {
        var out = new java.io.ByteArrayOutputStream();
        out.write(1);
        for (String part : List.of(tenant, namespace, actorType)) out.writeBytes(EventSourcedTypeV1.STRING.encode(checkName(part)));
        out.write(1); // The key is text.
        out.writeBytes(EventSourcedTypeV1.STRING.encode(checkName(key)));
        return out.toByteArray();
    }

    static String checkName(String name) {
        if (name == null || name.isBlank() || name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES
                || !Normalizer.isNormalized(name, Normalizer.Form.NFC)
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || (c >= 0xD800 && c <= 0xDFFF)))
            throw new JournalError("INVALID_NAME");
        return name;
    }

    /** The same each time an effect is sent, and different for every other effect. */
    static String effectId(byte[] stream, String operation, long position) {
        return java.util.HexFormat.of().formatHex(digest("atto-effect-v1", stream, operation, position));
    }

    /**
     * Makes the caller the only owner, with a new epoch. After this, earlier owners can
     * neither read nor write.
     */
    Taken take(byte[] stream) {
        return write(() -> {
            Head now = find(stream);
            long epoch = now == null ? 1 : now.epoch() + 1;
            if (now == null) change("INSERT INTO streams VALUES(?,?,0,?)", stream, epoch, genesis(stream));
            else change("UPDATE streams SET epoch=? WHERE id=?", epoch, stream);
            return new Taken(epoch, now == null ? 0 : now.version(), snapshot(stream));
        });
    }

    /** The checked events after a version, up to a limit. */
    Page read(byte[] stream, long epoch, long after) {
        return transaction("BEGIN", () -> {
            Head now = owned(stream, epoch);
            if (after < 0 || after > now.version()) throw new JournalError("INVALID_POSITION");
            byte[] chain = after == 0 ? genesis(stream) : eventDigest(stream, after);
            if (chain == null) throw corrupt();
            List<Event> events = new ArrayList<>();
            long last = after, bytes = 0;
            boolean full = false;
            try (PreparedStatement query = prepare("SELECT sequence,epoch,operation,kind,schema,payload,digest FROM events WHERE stream=? AND sequence>? ORDER BY sequence", stream, after);
                 ResultSet rows = query.executeQuery()) {
                while (!full && rows.next()) {
                    Event event = new Event(small(rows, 4), small(rows, 5), blob(rows, 6));
                    chain = digest("atto-journal-event-v1", chain, ++last, number(rows, 2), text(rows, 3),
                        event.kind(), event.schema(), event.payload());
                    if (number(rows, 1) != last || !Arrays.equals(blob(rows, 7), chain)) throw corrupt();
                    bytes += event.payload().length;
                    events.add(event);
                    full = events.size() == MAX_PAGE_EVENTS || bytes >= MAX_PAGE_BYTES;
                }
            }
            if (last > now.version() || (!full && last != now.version())
                    || (last == now.version() && !Arrays.equals(chain, now.digest()))) throw corrupt();
            return new Page(now.version(), events);
        });
    }

    /** Fails with STALE_EPOCH if a newer owner exists. */
    void checkOwner(byte[] stream, long epoch) { write(() -> owned(stream, epoch)); }

    /** The stored answer to an operation, or null if it is new. */
    Receipt find(byte[] stream, long epoch, String operation, byte[] request) {
        return write(() -> {
            owned(stream, epoch);
            return lookup(stream, operation, requestDigest(request));
        });
    }

    /** The stored answers of a transaction, one for each part, or null if it is new. */
    List<Receipt> findAll(List<Part> parts) {
        byte[] request = requestToAll(parts);
        return write(() -> {
            for (int i = 0; i < parts.size(); i++) ownedPart(parts, i);
            return lookupAll(parts, request);
        });
    }

    /**
     * Stores everything about one command, or nothing. A command that is stored already
     * gives its first answer.
     *
     * A failed commit can appear in the file later, after a crash. Only a repeat that
     * works settles what happened, so this tries again before it gives up.
     */
    Receipt append(byte[] stream, long epoch, Append append) {
        if (!append.fits()) throw new JournalError("TOO_LARGE");
        return settled(List.of(append), () -> List.of(appendOnce(stream, epoch, append))).get(0);
    }

    /**
     * The same for several actors at once: all of them change or none does, and no reader
     * sees only some of it. All parts have the same operation and the same request.
     */
    List<Receipt> appendAll(List<Part> parts) {
        byte[] request = requestToAll(parts);
        if (!Part.fit(parts)) throw new JournalError("TOO_LARGE");
        return settled(parts.stream().map(Part::append).toList(), () -> write(() -> {
            List<Head> now = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) now.add(ownedPart(parts, i));
            List<Receipt> old = lookupAll(parts, request);
            if (old != null) return old;
            for (int i = 0; i < parts.size(); i++) {
                if (promised(parts.get(i).stream()) != null) throw new JournalError("STREAM_RESERVED", false, null, i);
                if (now.get(i).version() != parts.get(i).append().expected()) throw new JournalError("VERSION_CONFLICT", false, null, i);
            }
            List<Receipt> out = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) out.add(insert(parts.get(i).stream(), now.get(i), parts.get(i).append(), request));
            return out;
        }));
    }

    private static List<Receipt> settled(List<Append> appends, Supplier<List<Receipt>> once) {
        boolean unknown = false;
        for (int attempt = 1;; attempt++) {
            try {
                List<Receipt> receipts = once.get();
                // What an earlier attempt stored is new to the caller. A command that was
                // stored before this one cannot end at this version, unless it has no events.
                boolean mine = unknown;
                for (int i = 0; i < appends.size(); i++)
                    mine &= receipts.get(i).version() == appends.get(i).expected() + appends.get(i).events().size();
                return mine ? receipts.stream().map(one -> new Receipt(one.version(), one.reply(), false)).toList() : receipts;
            } catch (JournalError error) {
                unknown |= error.unknown;
                if (!unknown) throw error;
                if (attempt == COMMIT_ATTEMPTS) throw new JournalError(error.getMessage(), true, error);
            }
        }
    }

    private Receipt appendOnce(byte[] stream, long epoch, Append append) {
        byte[] request = requestDigest(append.request());
        return write(() -> {
            Head now = owned(stream, epoch);
            Receipt old = lookup(stream, append.operation(), request);
            if (old != null) return old;
            if (promised(stream) != null) throw new JournalError("STREAM_RESERVED");
            if (now.version() != append.expected()) throw new JournalError("VERSION_CONFLICT");
            return insert(stream, now, append, request);
        });
    }

    // Actors in different journals change together in these steps. One actor is the home. The
    // others promise their change with prepare(). Then the home decides, with append() or
    // cancel(), and the others follow with commitPrepared() or cancel(). EventSourcedJournalsV1
    // does all of it. After COMMIT_FAILED, only a repeat that works settles what happened.

    /**
     * Stores a change that nobody sees yet. Until the decision, the stream takes no other
     * command and gives STREAM_RESERVED. `home` is for the one who has to find the decision.
     */
    Settled prepare(Part part, byte[] home) {
        Append append = part.append();
        byte[] stream = part.stream();
        if (!append.fits() || home.length > MAX_ITEM) throw new JournalError("TOO_LARGE");
        TransactionName name = TransactionName.of(append.operation(), append.request());
        return write(() -> {
            Head now = owned(stream, part.epoch());
            Settled old = decided(stream, name);
            if (old.decision() != Decision.NONE) return old;
            Promised other = promised(stream);
            if (other != null) {
                if (!other.name().operation().equals(name.operation())) throw new JournalError("STREAM_RESERVED");
                if (!other.name().same(name)) throw new JournalError("OPERATION_CONFLICT");
                return old;
            }
            if (now.version() != append.expected()) throw new JournalError("VERSION_CONFLICT");
            byte[] change = encoded(append);
            change("INSERT INTO prepared VALUES(?,?,?,?,?,?,?)", stream, name.operation(), name.request(), append.expected(), home, change,
                promiseDigest(stream, name, append.expected(), home, change));
            return old;
        });
    }

    /** Makes a promised change visible. The home has committed. */
    Receipt commitPrepared(byte[] stream, long epoch, TransactionName name) {
        return write(() -> {
            Head now = owned(stream, epoch);
            Settled old = decided(stream, name);
            if (old.decision() == Decision.COMMITTED) return old.receipt();
            if (old.decision() == Decision.CANCELLED) throw new JournalError("OPERATION_CONFLICT");
            Promised waiting = promised(stream);
            if (waiting == null || !waiting.name().operation().equals(name.operation())) throw new JournalError("NOT_PREPARED");
            if (!waiting.name().same(name)) throw new JournalError("OPERATION_CONFLICT");
            // Nothing else could move the head.
            if (waiting.change().expected() != now.version()) throw corrupt();
            change("DELETE FROM prepared WHERE stream=?", (Object) stream);
            return insert(stream, now, waiting.change(), name.request());
        });
    }

    /**
     * In the home, this decides that the transaction is cancelled, for good. In the others, it
     * follows that. OPERATION_CONFLICT means that it is committed.
     */
    Receipt cancel(byte[] stream, long epoch, TransactionName name, byte[] reply) {
        Append none = new Append(name.operation(), new byte[0], 0, List.of(), reply, List.of(), null);
        if (!none.fits()) throw new JournalError("TOO_LARGE");
        return write(() -> {
            Head now = owned(stream, epoch);
            Settled old = decided(stream, name);
            if (old.decision() == Decision.CANCELLED) return old.receipt();
            if (old.decision() == Decision.COMMITTED) throw new JournalError("OPERATION_CONFLICT");
            Promised waiting = promised(stream);
            if (waiting != null && waiting.name().operation().equals(name.operation())) {
                if (!waiting.name().same(name)) throw new JournalError("OPERATION_CONFLICT");
                change("DELETE FROM prepared WHERE stream=?", (Object) stream);
            }
            return insert(stream, now, none, cancelled(name.request()));
        });
    }

    /** What the stream waits for, or null. Anyone can ask. */
    InDoubt inDoubt(byte[] stream) {
        return transaction("BEGIN", () -> {
            Promised found = promised(stream);
            return found == null ? null : new InDoubt(found.name(), found.home());
        });
    }

    /** Streams of this tenant that wait for a decision, in their order, after a stream and up to a limit. */
    List<byte[]> waiting(byte[] after, int most) {
        var out = new java.io.ByteArrayOutputStream();
        out.write(1);
        out.writeBytes(EventSourcedTypeV1.STRING.encode(tenant));
        byte[] mine = out.toByteArray(), from = Arrays.compareUnsigned(after, mine) > 0 ? after : mine;
        return transaction("BEGIN", () -> {
            List<byte[]> found = new ArrayList<>();
            try (PreparedStatement query = prepare("SELECT stream FROM prepared WHERE stream>? AND substr(stream,1,?)=? ORDER BY stream LIMIT ?", from, mine.length, mine, most);
                 ResultSet rows = query.executeQuery()) {
                while (rows.next()) found.add(blob(rows, 1));
            }
            return found;
        });
    }

    /** What the home has decided. NONE can change. */
    Settled decision(byte[] home, TransactionName name) {
        return transaction("BEGIN", () -> {
            if (find(home) == null) throw new JournalError("UNKNOWN_STREAM");
            return decided(home, name);
        });
    }

    /**
     * Runs each work, and then makes everything that they stored safe with one disk write. A
     * work that fails undoes only what it did itself, and must catch the error. After an error
     * here, nothing of any work is known to be stored or not.
     */
    void together(List<Runnable> works) {
        write(() -> {
            grouped = true;
            try { works.forEach(Runnable::run); }
            finally { grouped = false; }
            // After some errors, SQLite itself has undone all of it. Then the commit fails.
            return null;
        });
    }

    /**
     * The actors are spread over several journals, and this is one of them. Programs that know
     * of only one must not open it any more, or they would start an actor again that lives
     * elsewhere.
     */
    void oneOfSeveral() {
        write(() -> {
            if (number("PRAGMA user_version") == SEVERAL) return null;
            if (number("SELECT count(*) FROM streams") != 0) throw new JournalError("JOURNAL_ORDER: a journal with actors cannot become one of several");
            execute("PRAGMA user_version=" + SEVERAL);
            return null;
        });
    }

    /** The receipt that ends a transaction in this stream, either way. */
    private Settled decided(byte[] stream, TransactionName name) throws SQLException {
        try (PreparedStatement query = prepare("SELECT request,head,reply FROM operations WHERE stream=? AND operation=?", stream, name.operation());
             ResultSet rows = query.executeQuery()) {
            if (!rows.next()) return new Settled(Decision.NONE, null);
            boolean committed = Arrays.equals(blob(rows, 1), name.request());
            if (!committed && !Arrays.equals(blob(rows, 1), cancelled(name.request()))) throw new JournalError("OPERATION_CONFLICT");
            return new Settled(committed ? Decision.COMMITTED : Decision.CANCELLED, new Receipt(number(rows, 2), blob(rows, 3), true));
        }
    }

    private Promised promised(byte[] stream) throws SQLException {
        try (PreparedStatement query = prepare("SELECT operation,request,expected,home,change,digest FROM prepared WHERE stream=?", (Object) stream);
             ResultSet rows = query.executeQuery()) {
            if (!rows.next()) return null;
            TransactionName name = new TransactionName(text(rows, 1), blob(rows, 2));
            long expected = number(rows, 3);
            byte[] home = blob(rows, 4), change = blob(rows, 5);
            if (!Arrays.equals(blob(rows, 6), promiseDigest(stream, name, expected, home, change))) throw corrupt();
            return new Promised(name, home, decoded(name.operation(), expected, change));
        }
    }

    private static byte[] cancelled(byte[] request) { return digest("atto-journal-cancelled-v1", (Object) request); }
    private static byte[] promiseDigest(byte[] stream, TransactionName name, long expected, byte[] home, byte[] change) {
        return digest("atto-journal-promise-v1", stream, name.operation(), name.request(), expected, home, change);
    }

    /** The reply, the events and the outbox, as atto-eventlog.rs writes them. */
    private static byte[] encoded(Append append) {
        var out = new java.io.ByteArrayOutputStream();
        put(out, append.reply());
        put(out, append.events().size());
        for (Event event : append.events()) {
            put(out, event.kind());
            put(out, event.schema());
            put(out, event.payload());
        }
        put(out, append.outbox().size());
        for (byte[] item : append.outbox()) put(out, item);
        return out.toByteArray();
    }
    static void put(java.io.ByteArrayOutputStream out, int number) { out.writeBytes(ByteBuffer.allocate(4).putInt(number).array()); }
    /** With its length in front. */
    static void put(java.io.ByteArrayOutputStream out, byte[] bytes) { put(out, bytes.length); out.writeBytes(bytes); }
    private static Append decoded(String operation, long expected, byte[] change) {
        try {
            ByteBuffer in = ByteBuffer.wrap(change);
            byte[] reply = item(in);
            List<Event> events = new ArrayList<>();
            for (int left = in.getInt(); left != 0; left--) events.add(new Event(in.getInt(), in.getInt(), item(in)));
            List<byte[]> outbox = new ArrayList<>();
            for (int left = in.getInt(); left != 0; left--) outbox.add(item(in));
            if (in.hasRemaining()) throw corrupt();
            return new Append(operation, new byte[0], expected, events, reply, outbox, null);
        } catch (java.nio.BufferUnderflowException error) { throw corrupt(); }
    }
    static byte[] item(ByteBuffer in) {
        int length = in.getInt();
        if (length < 0 || length > in.remaining()) throw corrupt();
        byte[] out = new byte[length];
        in.get(out);
        return out;
    }

    /** Writes all rows of one command. */
    private Receipt insert(byte[] stream, Head now, Append append, byte[] request) throws SQLException {
        long version = now.version();
        byte[] chain = now.digest();
        for (Event event : append.events()) {
            chain = digest("atto-journal-event-v1", chain, ++version, now.epoch(), append.operation(),
                event.kind(), event.schema(), event.payload());
            change("INSERT INTO events VALUES(?,?,?,?,?,?,?,?)", stream, version, now.epoch(), append.operation(),
                event.kind(), event.schema(), event.payload(), chain);
        }
        change("INSERT INTO operations VALUES(?,?,?,?,?,?)", stream, append.operation(), request,
            version, append.events().size(), append.reply());
        for (int i = 0; i < append.outbox().size(); i++)
            change("INSERT INTO outbox(stream,operation,position,payload) VALUES(?,?,?,?)",
                stream, append.operation(), i, append.outbox().get(i));
        change("UPDATE streams SET head=?,digest=? WHERE id=?", version, chain, stream);
        if (append.snapshot() != null) save(stream, now.epoch(), version, chain, append.snapshot());
        return new Receipt(version, append.reply(), false);
    }

    /** Saves the state at the newest version, so that the next owner reads fewer events. */
    void saveSnapshot(byte[] stream, long epoch, long version, byte[] state) {
        write(() -> {
            Head now = owned(stream, epoch);
            if (now.version() != version || version < 1) throw new JournalError("VERSION_CONFLICT");
            save(stream, epoch, version, now.digest(), state);
            return null;
        });
    }

    /** Effects that are not confirmed, oldest first, after an entry and up to a limit. */
    List<Pending> pending(byte[] stream, long epoch, long after) {
        return transaction("BEGIN", () -> {
            owned(stream, epoch);
            List<Pending> out = new ArrayList<>();
            try (PreparedStatement query = prepare("SELECT entry,operation,position,payload FROM outbox WHERE stream=? AND delivered=0 AND entry>? ORDER BY entry LIMIT 256", stream, after);
                 ResultSet rows = query.executeQuery()) {
                while (rows.next()) out.add(new Pending(number(rows, 1), text(rows, 2), number(rows, 3), blob(rows, 4)));
            }
            return out;
        });
    }

    /** Records that the receiver has stored an effect. Repeating it does no harm. */
    void confirm(byte[] stream, long epoch, String operation, long position) {
        write(() -> {
            owned(stream, epoch);
            if (update("UPDATE outbox SET delivered=1 WHERE stream=? AND operation=? AND position=?", stream, operation, position) != 1)
                throw new JournalError("UNKNOWN_EFFECT");
            return null;
        });
    }

    private Head find(byte[] stream) throws SQLException {
        try (PreparedStatement query = prepare("SELECT epoch,head,digest FROM streams WHERE id=?", (Object) stream);
             ResultSet rows = query.executeQuery()) {
            return rows.next() ? new Head(number(rows, 1), number(rows, 2), blob(rows, 3)) : null;
        }
    }
    private Head owned(byte[] stream, long epoch) throws SQLException {
        Head now = find(stream);
        if (now == null || now.epoch() != epoch) throw new JournalError("STALE_EPOCH");
        return now;
    }
    private byte[] eventDigest(byte[] stream, long version) throws SQLException {
        try (PreparedStatement query = prepare("SELECT digest FROM events WHERE stream=? AND sequence=?", stream, version);
             ResultSet rows = query.executeQuery()) {
            return rows.next() ? blob(rows, 1) : null;
        }
    }
    private Head ownedPart(List<Part> parts, int i) throws SQLException {
        try { return owned(parts.get(i).stream(), parts.get(i).epoch()); }
        catch (JournalError error) { throw new JournalError(error.getMessage(), false, error, i); }
    }
    /** All receipts, or null if there is none. */
    private List<Receipt> lookupAll(List<Part> parts, byte[] request) throws SQLException {
        List<Receipt> out = new ArrayList<>();
        int missing = -1;
        for (int i = 0; i < parts.size(); i++) {
            Receipt found;
            try { found = lookup(parts.get(i).stream(), parts.get(i).append().operation(), request); }
            catch (JournalError error) { throw new JournalError(error.getMessage(), false, error, i); }
            if (found != null) out.add(found);
            else if (missing < 0) missing = i;
        }
        // They were stored together, and the digest names all streams. So one that is
        // missing was lost.
        if (!out.isEmpty() && missing >= 0) throw new JournalError("CORRUPT_JOURNAL", false, null, missing);
        return out.isEmpty() ? null : out;
    }
    /** The request is already the digest to compare. */
    private Receipt lookup(byte[] stream, String operation, byte[] request) throws SQLException {
        try (PreparedStatement query = prepare("SELECT request,head,reply FROM operations WHERE stream=? AND operation=?", stream, operation);
             ResultSet rows = query.executeQuery()) {
            if (!rows.next()) return null;
            if (!Arrays.equals(blob(rows, 1), request)) throw new JournalError("OPERATION_CONFLICT");
            return new Receipt(number(rows, 2), blob(rows, 3), true);
        }
    }

    /** Null if there is none, or if it does not belong to the event that it names. */
    private Snapshot snapshot(byte[] stream) throws SQLException {
        try (PreparedStatement query = prepare("SELECT sequence,epoch,schema,state,digest FROM snapshots WHERE stream=?", (Object) stream);
             ResultSet rows = query.executeQuery()) {
            if (!rows.next()) return null;
            Snapshot out = new Snapshot(number(rows, 1), small(rows, 3), blob(rows, 4));
            byte[] event = eventDigest(stream, out.version());
            return event != null && Arrays.equals(blob(rows, 5), digest("atto-journal-snapshot-v1", event, out.version(),
                number(rows, 2), out.schema(), out.state())) ? out : null;
        }
    }
    private void save(byte[] stream, long epoch, long version, byte[] event, byte[] state) throws SQLException {
        if (state.length > MAX_ITEM) throw new JournalError("TOO_LARGE");
        change("INSERT OR REPLACE INTO snapshots VALUES(?,?,?,?,?,?)", stream, version, epoch, SNAPSHOT_SCHEMA, state,
            digest("atto-journal-snapshot-v1", event, version, epoch, SNAPSHOT_SCHEMA, state));
    }

    private static byte[] genesis(byte[] stream) { return digest("atto-journal-genesis-v1", (Object) stream); }
    private static byte[] requestDigest(byte[] request) { return digest("atto-journal-request-v1", (Object) request); }

    /** What a transaction asks of whom, in any order. Each actor gives its stream and the digest of its command. */
    static byte[] transactionRequest(List<byte[]> streams, List<byte[]> commands) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < streams.size(); i++) order.add(i);
        order.sort((a, b) -> Arrays.compareUnsigned(streams.get(a), streams.get(b)));
        List<Object> parts = new ArrayList<>();
        for (int i : order) parts.addAll(List.of(streams.get(i), commands.get(i)));
        return digest("atto-transaction-v1", parts.toArray());
    }
    /** A digest of the request that covers all streams, in any order. */
    private static byte[] requestToAll(List<Part> parts) {
        if (parts.isEmpty() || parts.size() > MAX_STREAMS) throw new JournalError("INVALID_PARTS");
        Append first = parts.get(0).append();
        List<Object> all = new ArrayList<>(parts.stream().map(Part::stream).sorted(Arrays::compareUnsigned).toList());
        for (int i = 0; i < parts.size(); i++) {
            Append append = parts.get(i).append();
            if (!append.operation().equals(first.operation()) || !Arrays.equals(append.request(), first.request())
                    || i > 0 && Arrays.equals((byte[]) all.get(i - 1), (byte[]) all.get(i))) throw new JournalError("INVALID_PARTS");
        }
        all.add(0, requestDigest(first.request()));
        return digest("atto-journal-request-to-all-v1", all.toArray());
    }

    /** Parts cannot run into each other, because each one has its length in front. An Integer has 4 bytes. */
    static byte[] digest(String name, Object... parts) {
        try {
            MessageDigest out = MessageDigest.getInstance("SHA-256");
            out.update(name.getBytes(StandardCharsets.UTF_8));
            out.update((byte) 0);
            for (Object part : parts) {
                byte[] bytes = part instanceof Long number ? ByteBuffer.allocate(8).putLong(number).array()
                    : part instanceof Integer number ? ByteBuffer.allocate(4).putInt(number).array()
                    : part instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : (byte[]) part;
                out.update(ByteBuffer.allocate(8).putLong(bytes.length).array());
                out.update(bytes);
            }
            return out.digest();
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    /** Waits for every other writer first. */
    private <T> T write(Work<T> work) { return transaction("BEGIN IMMEDIATE", work); }

    private synchronized <T> T transaction(String begin, Work<T> work) {
        try {
            if (grouped) return step(work);
            execute(begin);
            try {
                T out = work.run();
                try { commit(); }
                catch (SQLException error) { throw new JournalError("COMMIT_FAILED", true, error); }
                return out;
            } catch (SQLException | RuntimeException | Error error) {
                try { execute("ROLLBACK"); } catch (SQLException second) { error.addSuppressed(second); }
                throw error;
            }
        } catch (SQLException error) { throw new JournalError("SQLITE_FAILURE", error); }
    }
    /** The same inside of together(). */
    private <T> T step(Work<T> work) throws SQLException {
        execute("SAVEPOINT step");
        try {
            T out = work.run();
            execute("RELEASE step");
            return out;
        } catch (SQLException | RuntimeException | Error error) {
            try { execute("ROLLBACK TO step"); execute("RELEASE step"); } catch (SQLException second) { error.addSuppressed(second); }
            throw error;
        }
    }
    /** Tests replace this to lose a commit or its answer. */
    void commit() throws SQLException { execute("COMMIT"); }

    private void execute(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) { statement.execute(sql); }
    }
    private long number(String sql) throws SQLException {
        try (Statement statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            return rows.next() ? number(rows, 1) : 0;
        }
    }
    private PreparedStatement prepare(String sql, Object... values) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) {
                if (values[i] instanceof byte[] bytes) statement.setBytes(i + 1, bytes);
                else if (values[i] instanceof String text) statement.setString(i + 1, text);
                else statement.setLong(i + 1, ((Number) values[i]).longValue());
            }
            return statement;
        } catch (SQLException | RuntimeException error) {
            statement.close();
            throw error;
        }
    }
    private int update(String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(sql, values)) { return statement.executeUpdate(); }
    }
    /** Runs a statement that must change one row. */
    private void change(String sql, Object... values) throws SQLException {
        if (update(sql, values) != 1) throw new JournalError("SQLITE_WRITE_SUPPRESSED");
    }

    private static JournalError corrupt() { return new JournalError("CORRUPT_JOURNAL"); }
    private static long number(ResultSet rows, int column) throws SQLException {
        Object value = rows.getObject(column);
        if (!(value instanceof Integer || value instanceof Long)) throw corrupt();
        return ((Number) value).longValue();
    }
    private static int small(ResultSet rows, int column) throws SQLException {
        long value = number(rows, column);
        if (value < 0 || value > Integer.MAX_VALUE) throw corrupt();
        return (int) value;
    }
    private static String text(ResultSet rows, int column) throws SQLException {
        if (!(rows.getObject(column) instanceof String value)) throw corrupt();
        return value;
    }
    private static byte[] blob(ResultSet rows, int column) throws SQLException {
        if (!(rows.getObject(column) instanceof byte[] value)) throw corrupt();
        return value;
    }
}
