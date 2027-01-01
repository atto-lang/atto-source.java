package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteLimits;
import org.sqlite.SQLiteOpenMode;

/** Bounded JDBC backend for the compiler-bound std.db.sqlite ABI. */
public final class SourceSqlite {
    private static final int AUTH = 23, MISUSE = 21, BUSY = 5, TOO_BIG = 18;
    private static final int MAX_CONNECTIONS = 64, MAX_STATEMENTS = 64;
    private static final int MAX_SQL_BYTES = 65_536, MAX_TEXT_BYTES = 1_048_576, MAX_PARAMETERS = 128;
    private static final long STEP_NANOS = 100_000_000L;
    private static final Set<String> DENIED_SQL_WORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER", "ATTACH", "DETACH",
            "PRAGMA", "VACUUM", "REINDEX", "ANALYZE", "BEGIN", "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE",
            "LOAD_EXTENSION", "READFILE", "WRITEFILE", "FTS3_TOKENIZER");
    public record DbError(long code, String message) { }
    public record Operation(Object value, DbError error) { }

    private final OresContext context;
    private final Set<Connection> connections = Collections.newSetFromMap(new IdentityHashMap<>());
    private int opening;

    public SourceSqlite(OresContext context) { this.context = Objects.requireNonNull(context); }
    private static Operation success(Object value) { return new Operation(value, null); }
    private static Operation failure(int code, String message) {
        return new Operation(null, new DbError(code == 0 ? MISUSE : code, message));
    }
    private static Operation sqlFailure(SQLException failure, String operation) {
        return failure(failure.getErrorCode(), operation + " failed");
    }

    public Operation openReadonly(String rawPath) {
        synchronized (this) {
            if (connections.size() + opening >= MAX_CONNECTIONS) return failure(BUSY, "SQLite connection quota exceeded");
            opening++;
        }
        java.sql.Connection db = null;
        Connection admitted = null;
        try {
            Path path = NativeIo.authorizeRegularReadFile(context, rawPath, "sqlite.open_readonly");
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            // Initial read-only snapshot profile rejects WAL-format databases.
            // Immutable mode prevents opening ungranted journal/SHM sidecars.
            byte[] header;
            try (var input = Files.newInputStream(path)) { header = input.readNBytes(100); }
            if (header.length != 100 || !new String(header, 0, 16, StandardCharsets.US_ASCII)
                    .equals("SQLite format 3\0") || header[18] != 1 || header[19] != 1) {
                return failure(AUTH, "SQLite requires an existing rollback-format read-only snapshot");
            }
            SQLiteConfig config = new SQLiteConfig();
            config.setReadOnly(true);
            config.setOpenMode(SQLiteOpenMode.FULLMUTEX);
            config.setOpenMode(SQLiteOpenMode.PRIVATECACHE);
            config.setBusyTimeout(0);
            config.enableLoadExtension(false);
            config.setTempStore(SQLiteConfig.TempStore.MEMORY);
            db = DriverManager.getConnection("jdbc:sqlite:" + path.toUri().toASCIIString()
                    + "?mode=ro&immutable=1", config.toProperties());
            if (!db.isReadOnly()) return failure(AUTH, "SQLite read-only admission failed");
            SQLiteConnection sqlite = db.unwrap(SQLiteConnection.class);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_LENGTH, MAX_TEXT_BYTES);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_SQL_LENGTH, MAX_SQL_BYTES);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_COLUMN, 128);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_EXPR_DEPTH, 64);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_COMPOUND_SELECT, 32);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_VARIABLE_NUMBER, MAX_PARAMETERS);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0);
            sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_WORKER_THREADS, 0);
            try (var settings = db.createStatement()) {
                settings.execute("PRAGMA trusted_schema=OFF");
                settings.execute("PRAGMA query_only=ON");
            }
            admitted = new Connection(db, path, attributes);
            context.nativeIo().register(admitted);
            synchronized (this) { connections.add(admitted); }
            db = null;
            return success(admitted);
        } catch (SecurityException | IOException | IllegalArgumentException failure) {
            return failure(AUTH, "SQLite read-only path admission failed");
        } catch (SQLException failure) {
            return sqlFailure(failure, "SQLite open");
        } catch (Exception failure) {
            return failure(MISUSE, "SQLite connection registration failed");
        } finally {
            synchronized (this) { opening--; }
            if (db != null) {
                if (admitted != null) context.nativeIo().unregister(admitted);
                try { db.close(); } catch (SQLException failure) {
                    throw new IllegalStateException("SQLite rejected connection cleanup failed", failure);
                }
            }
        }
    }

    /** Authenticate logical execution or persistent actor allocation domain. */
    private record Owner(Object actorDomain, ExecutionContext.ExecutionId task) {
        static Owner current() {
            ExecutionContext execution = OresScheduler.currentExecutionContext();
            return new Owner(ActorRuntime.currentActorExecutionDomain(), execution == null ? null : execution.id());
        }
        boolean matches() {
            Owner caller = current();
            return actorDomain != null ? actorDomain == caller.actorDomain :
                    caller.actorDomain == null && Objects.equals(task, caller.task);
        }
    }

    // Called after physical quiescence, even on failed startup and forced
    // stop. Do not hold the registry lock while closing a JDBC connection.
    void retireActorConnections(Object domain) {
        Objects.requireNonNull(domain, "domain");
        Connection[] snapshot;
        synchronized (this) {
            if (connections.isEmpty()) return;
            snapshot = connections.stream().filter(c -> c.owner.actorDomain() == domain)
                    .toArray(Connection[]::new);
        }
        Throwable failure = null;
        for (Connection connection : snapshot) {
            try { connection.close(); }
            catch (SQLException | RuntimeException | Error cleanup) {
                failure = CleanupFailurePrecedence.merge(failure, cleanup);
            }
        }
        if (failure != null) CleanupFailurePrecedence.throwUnchecked(failure);
    }

    public final class Connection implements AutoCloseable {
        private final Owner owner = Owner.current();
        private final Path path;
        private final BasicFileAttributes original;
        private final Set<Statement> statements = Collections.newSetFromMap(new IdentityHashMap<>());
        private java.sql.Connection db;

        private Connection(java.sql.Connection db, Path path, BasicFileAttributes original) {
            this.db = db;
            this.path = path;
            this.original = original;
        }

        public synchronized boolean canStoreInCurrentActor() {
            return db != null && owner.actorDomain() != null && owner.matches() && statements.isEmpty();
        }

        private DbError denied() {
            if (db == null) return new DbError(MISUSE, "SQLite connection is retired");
            if (!owner.matches()) return new DbError(AUTH, "SQLite connection belongs to another execution");
            try {
                context.requirePermission(RuntimePermissions.Permission.READ, path.toString(), "sqlite.read");
                BasicFileAttributes current = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!current.isRegularFile() || !Objects.equals(original.fileKey(), current.fileKey())
                        || original.size() != current.size()
                        || !original.lastModifiedTime().equals(current.lastModifiedTime())) {
                    return new DbError(AUTH, "SQLite snapshot changed after open");
                }
            } catch (IOException | SecurityException failure) {
                return new DbError(AUTH, "SQLite snapshot authority failed");
            }
            return null;
        }

        public synchronized Operation prepare(String sql) {
            DbError denied = denied();
            if (denied != null) return new Operation(null, denied);
            if (statements.size() >= MAX_STATEMENTS) return failure(BUSY, "SQLite statement quota exceeded");
            if (!singleReadonlySelect(sql)) return failure(AUTH, "SQLite requires a single read-only query");
            PreparedStatement prepared = null;
            try {
                prepared = db.prepareStatement(sql);
                int parameters = prepared.getParameterMetaData().getParameterCount();
                if (parameters < 0 || parameters > MAX_PARAMETERS) return failure(TOO_BIG, "SQLite parameter quota exceeded");
                Statement statement = new Statement(this, prepared, parameters);
                statements.add(statement);
                prepared = null;
                return success(statement);
            } catch (SQLException failure) { return sqlFailure(failure, "SQLite prepare"); }
            finally {
                if (prepared != null) {
                    try { prepared.close(); }
                    catch (SQLException failure) {
                        throw new IllegalStateException("SQLite rejected statement cleanup failed", failure);
                    }
                }
            }
        }

        public synchronized Operation retire() {
            if (db == null) return failure(MISUSE, "SQLite connection already retired");
            if (!owner.matches()) return failure(AUTH, "SQLite foreign connection retirement");
            if (!statements.isEmpty()) return failure(BUSY, "SQLite connection has live statements");
            try { close(); return success(true); }
            catch (SQLException failure) { return sqlFailure(failure, "SQLite close"); }
        }

        /** Trusted context retirement, after guest execution has quiesced. */
        @Override public synchronized void close() throws SQLException {
            if (db == null) return;
            SQLException first = null;
            for (Statement statement : Set.copyOf(statements)) {
                try { statement.closeTrusted(); }
                catch (SQLException failure) {
                    if (first == null) first = failure; else first.addSuppressed(failure);
                }
            }
            try { db.close(); }
            catch (SQLException failure) {
                if (first == null) first = failure; else first.addSuppressed(failure);
            }
            if (first != null) throw first;
            db = null;
            synchronized (SourceSqlite.this) { connections.remove(this); }
            context.nativeIo().unregister(this);
        }
    }

    public static final class Statement {
        private final Connection connection;
        private final boolean[] bound;
        private PreparedStatement prepared;
        private ResultSet cursor;
        private boolean started, row, done, failed;

        private Statement(Connection connection, PreparedStatement prepared, int parameters) {
            this.connection = connection;
            this.prepared = prepared;
            bound = new boolean[parameters];
        }

        private DbError denied() {
            if (prepared == null || failed) return new DbError(MISUSE, "SQLite statement retired or failed");
            return connection.denied();
        }

        public Operation bindText(long index, String text) {
            synchronized (connection) {
                DbError denied = denied();
                if (denied != null) return new Operation(null, denied);
                if (started || index < 1 || index > bound.length || !validText(text, MAX_TEXT_BYTES)) {
                    return failure(MISUSE, "SQLite invalid parameter binding");
                }
                try {
                    prepared.setString((int) index, text);
                    bound[(int) index - 1] = true;
                    return success(true);
                } catch (SQLException failure) { return sqlFailure(failure, "SQLite bind"); }
            }
        }

        public Operation step() {
            synchronized (connection) {
                DbError denied = denied();
                if (denied != null) return new Operation(null, denied);
                if (done) return success(false);
                if (!started) {
                    for (boolean parameter : bound) if (!parameter) return failure(MISUSE, "SQLite unbound parameter");
                }
                long deadline = System.nanoTime() + STEP_NANOS;
                try {
                    ProgressHandler.setHandler(connection.db, 1000, new ProgressHandler() {
                        private int remaining = 1000;
                        @Override protected int progress() {
                            return --remaining <= 0 || System.nanoTime() - deadline >= 0 ? 1 : 0;
                        }
                    });
                    try {
                        if (!started) { started = true; cursor = prepared.executeQuery(); }
                        row = cursor.next();
                        done = !row;
                        return success(row);
                    } finally { ProgressHandler.clearHandler(connection.db); }
                } catch (SQLException failure) {
                    failed = true;
                    row = false;
                    return sqlFailure(failure, "SQLite step");
                }
            }
        }

        public Operation columnText(long index) {
            synchronized (connection) {
                DbError denied = denied();
                if (denied != null) return new Operation(null, denied);
                if (!row || index < 0 || index >= 128) return failure(MISUSE, "SQLite column unavailable");
                try {
                    int column = (int) index + 1;
                    if (column > cursor.getMetaData().getColumnCount() || !(cursor.getObject(column) instanceof String)) {
                        return failure(MISUSE, "SQLite column is not non-null TEXT");
                    }
                    byte[] bytes = cursor.getBytes(column);
                    if (bytes.length > MAX_TEXT_BYTES) return failure(TOO_BIG, "SQLite text quota exceeded");
                    String text = StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes)).toString();
                    return success(text);
                } catch (CharacterCodingException failure) { return failure(MISUSE, "SQLite text is not UTF-8"); }
                catch (SQLException failure) { return sqlFailure(failure, "SQLite column read"); }
            }
        }

        public Operation retire() {
            synchronized (connection) {
                if (prepared == null) return failure(MISUSE, "SQLite statement already retired");
                if (!connection.owner.matches()) return failure(AUTH, "SQLite foreign statement retirement");
                try { closeTrusted(); return success(true); }
                catch (SQLException failure) { return sqlFailure(failure, "SQLite statement close"); }
            }
        }

        private void closeTrusted() throws SQLException {
            if (prepared == null) return;
            prepared.close();
            prepared = null;
            cursor = null;
            row = false;
            connection.statements.remove(this);
        }
    }

    private static boolean validText(String value, int maxBytes) {
        if (value == null || value.length() > maxBytes) return false;
        try {
            return StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
                    .remaining() <= maxBytes;
        } catch (CharacterCodingException failure) { return false; }
    }

    /** Conservative JDBC query admission: SELECT/CTE only, no trailing statement or external-I/O function. */
    static boolean singleReadonlySelect(String sql) {
        if (!validText(sql, MAX_SQL_BYTES) || sql.indexOf('\0') >= 0) return false;
        boolean first = true, ended = false;
        for (int i = 0; i < sql.length();) {
            char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) { i++; continue; }
            if (ch == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < sql.length() && sql.charAt(i) != '\n') i++;
                continue;
            }
            if (ch == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) return false;
                i = end + 2;
                continue;
            }
            if (ended) return false;
            if (ch == ';') { if (first) return false; ended = true; i++; continue; }
            if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                if (first) return false;
                char close = ch == '[' ? ']' : ch;
                StringBuilder quoted = new StringBuilder();
                boolean closed = false;
                for (i++; i < sql.length(); i++) {
                    char next = sql.charAt(i);
                    if (next == close) {
                        if (ch != '[' && i + 1 < sql.length() && sql.charAt(i + 1) == close) {
                            quoted.append(close); i++; continue;
                        }
                        i++; closed = true; break;
                    }
                    quoted.append(next);
                }
                if (!closed || ch != '\'' && forbiddenWord(quoted.toString())) return false;
                continue;
            }
            if (Character.isLetter(ch) || ch == '_') {
                int start = i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
                String word = sql.substring(start, i).toUpperCase(Locale.ROOT);
                if (first && !word.equals("SELECT") && !word.equals("WITH")) return false;
                if (forbiddenWord(word)) return false;
                first = false;
                continue;
            }
            if (first) return false;
            i++;
        }
        return !first;
    }

    private static boolean forbiddenWord(String word) {
        String upper = word.toUpperCase(Locale.ROOT);
        return DENIED_SQL_WORDS.contains(upper) || upper.startsWith("PRAGMA_");
    }
}
