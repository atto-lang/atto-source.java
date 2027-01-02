package dev.oreslang.runtime.persistence;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.sqlite.util.LibraryLoaderUtil;

/** What the tests of event-sourced actors share. */
final class EventSourcedTestKit {
    private EventSourcedTestKit() {}

    interface Body { void run(ActorRuntime runtime, EventSourcedJournalV2 journal) throws Exception; }

    static String resource(String name) throws IOException {
        try (var input = EventSourcedTestKit.class.getResourceAsStream("/durable-actor/" + name)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static EventSourcedProgramV1 compile(Path folder, String source) throws Exception {
        Path output = Files.createTempDirectory(folder, "actor");
        EventSourcedActorSourceV1.compile(source, output);
        return EventSourcedActorSourceV1.load(output);
    }

    static void withJournal(Path file, Body body) throws Exception {
        try (var journal = new EventSourcedJournalV2(file, "tenant-a"); ActorRuntime runtime = new ActorRuntime()) {
            body.run(runtime, journal);
        }
    }

    static Reply get(CompletionStage<Reply> reply) throws Exception {
        return reply.toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    static Reply committed(Object state, long version) { return new Reply(Status.COMMITTED, state, version, false, ""); }
    /** The answer to a retry. It has no state. */
    static Reply again(long version) { return new Reply(Status.COMMITTED, null, version, true, ""); }
    static Reply refused(long version, boolean duplicate, String reason) {
        return new Reply(Status.REFUSED, null, version, duplicate, reason);
    }
    /** An answer about a command that is not stored. */
    static Reply not(Status status, String detail) { return new Reply(status, null, 0, false, detail); }

    /** Stores a command as one event, or n events of 1 for a command of -n. */
    static final class Counting implements EventSourcedProgramV1 {
        final int factor;
        Counting(int factor) { this.factor = factor; }
        @Override public String namespace() { return "demo.count"; }
        @Override public String actorType() { return "Counting.total"; }
        @Override public EventSourcedTypeV1 stateType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 commandType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 eventType() { return EventSourcedTypeV1.INT; }
        @Override public Object initialState() { return 0L; }
        @Override public byte[] replayRules() { byte[] rules = new byte[32]; rules[0] = (byte) factor; return rules; }
        @Override public Decision decide(Object state, Object command) {
            long n = (Long) command;
            return new Decision(n < 0 ? Collections.nCopies((int) -n, 1L) : List.of(command), null);
        }
        @Override public Object applyEvent(Object state, Object event) { return (Long) state + (Long) event * factor; }
    }

    /** A shared file of test vectors. */
    static Map<String, Object> vectors(String name) throws IOException {
        try (JsonParser json = new JsonFactory().createParser(resource(name))) {
            json.nextToken();
            return map(json(json));
        }
    }
    static Object json(JsonParser in) throws IOException {
        switch (in.currentToken()) {
            case START_OBJECT -> {
                Map<String, Object> out = new LinkedHashMap<>();
                while (in.nextToken() != JsonToken.END_OBJECT) {
                    String name = in.currentName();
                    in.nextToken();
                    out.put(name, json(in));
                }
                return out;
            }
            case START_ARRAY -> {
                List<Object> out = new ArrayList<>();
                while (in.nextToken() != JsonToken.END_ARRAY) out.add(json(in));
                return out;
            }
            case VALUE_TRUE, VALUE_FALSE -> { return in.getBooleanValue(); }
            default -> { return in.getText(); }
        }
    }
    @SuppressWarnings("unchecked") static Map<String, Object> map(Object json) { return (Map<String, Object>) json; }
    @SuppressWarnings("unchecked") static List<Map<String, Object>> list(Object json) { return (List<Map<String, Object>>) json; }

    static final Map<String, String> ORDER = Map.of("streams", "id", "events", "stream,sequence",
        "operations", "stream,head,operation", "outbox", "entry", "snapshots", "stream");
    static void sql(Path file, String... statements) throws SQLException {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            for (String statement : statements) sql.execute(statement);
        }
    }

    /** Every row, in the form of the vectors. */
    static Map<String, Object> rows(Path file) throws SQLException {
        Map<String, Object> out = new HashMap<>();
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            for (var table : ORDER.entrySet()) try (var rows = sql.executeQuery("SELECT * FROM " + table.getKey() + " ORDER BY " + table.getValue())) {
                List<Object> found = new ArrayList<>();
                while (rows.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++)
                        row.put(rows.getMetaData().getColumnName(i), rows.getObject(i) instanceof byte[] bytes
                            ? Map.of("blob", HexFormat.of().formatHex(bytes)) : rows.getObject(i).toString());
                    found.add(row);
                }
                out.put(table.getKey(), found);
            }
        }
        return out;
    }

    /** Fails some commits, before or after they happen. */
    static final class Failing extends EventSourcedJournalV2 {
        volatile int lose, hide;
        Failing(Path file) { super(file, "tenant-a"); }
        @Override void commit() throws SQLException {
            if (lose > 0) { lose--; throw new SQLException("lost"); }
            super.commit();
            if (hide > 0) { hide--; throw new SQLException("hidden"); }
        }
    }

    /** Starts a main class of these tests. `guests` has the copy of the SQLite library. */
    static ProcessBuilder java(Path guests, Class<?> main, String... arguments) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
            "-Dorg.sqlite.lib.path=" + guests, "-Dorg.sqlite.lib.name=" + LibraryLoaderUtil.getNativeLibName(),
            "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), main.getName()));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command);
    }

    /**
     * Every process that a test starts loads this copy. By default the driver unpacks a new
     * one at each start, and macOS can take 15 seconds to check a new library.
     */
    static void copySqlite(Path guests) throws IOException {
        try (var library = EventSourcedTestKit.class.getResourceAsStream(
                LibraryLoaderUtil.getNativeLibResourcePath() + "/" + LibraryLoaderUtil.getNativeLibName())) {
            Files.copy(library, guests.resolve(LibraryLoaderUtil.getNativeLibName()));
        }
    }
}
