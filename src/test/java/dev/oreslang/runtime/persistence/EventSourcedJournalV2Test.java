package dev.oreslang.runtime.persistence;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Effect;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedTestKit.Counting;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.oreslang.runtime.persistence.EventSourcedTestKit.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares stored files with the ones that the Rust journal wrote. The vectors are a
 * copy of conformance/event-sourced-storage/vectors-v2.json in atto-spec.
 */
@Timeout(60)
final class EventSourcedJournalV2Test {
    private static final Map<String, String> ORDER = Map.of("streams", "id", "events", "stream,sequence",
        "operations", "stream,head,operation", "outbox", "entry", "snapshots", "stream");
    private static final String COUNTER = """
        use namespace demo.count;
        define enum Ev { Added { amount: int }, Reset }
        define durable actor Counter implements EventSourced<int, int, Ev> as
          state { let int total = 0; }
          pure decide(int total, int change): Result<Array<Ev>, string> { if (change == 0) { return Ok([Ev.Reset]); } return Ok([Ev.Added({ amount: change })]); }
          pure apply_event(int total, Ev event): int { do match event over on Ev.Added { amount } -> { return total + amount; } on Ev.Reset -> { return 0; } end }
        end
        """;
    private static Map<String, Object> vectors;
    private static EventSourcedProgramV1 bank, counter, firstCounter;
    @TempDir static Path guests;
    @TempDir Path folder;
    private int files;

    @BeforeAll
    static void prepare() throws Exception {
        try (JsonParser json = new JsonFactory().createParser(resource("storage-vectors-v2.json"))) {
            json.nextToken();
            vectors = map(json(json));
        }
        bank = compile(guests, resource("publishing_account.atto"));
        counter = compile(guests, COUNTER);
        firstCounter = compile(guests, COUNTER.replace(", Reset }", " }").replace("if (change == 0) { return Ok([Ev.Reset]); } ", "").replace("on Ev.Reset -> { return 0; } ", ""));
    }

    private static Object json(JsonParser in) throws IOException {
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
    @SuppressWarnings("unchecked") private static Map<String, Object> map(Object json) { return (Map<String, Object>) json; }
    @SuppressWarnings("unchecked") private static List<Map<String, Object>> list(Object json) { return (List<Map<String, Object>>) json; }

    /** The vectors write an int as text. */
    private static Object value(EventSourcedTypeV1 type, Object json) {
        if (json instanceof String text) return type.equals(EventSourcedTypeV1.INT) ? Long.valueOf(text) : text;
        String name = (String) map(json).getOrDefault("case", "");
        Map<String, Object> fields = new HashMap<>(map(map(json).getOrDefault("fields", Map.of())));
        for (var field : type.named(name).fields()) fields.computeIfPresent(field.name(), (k, v) -> value(field.type(), v));
        return type.value(name, fields);
    }

    private Path fresh() { return folder.toAbsolutePath().resolve("journal-" + ++files + ".db"); }
    private static void sql(Path file, String... statements) throws SQLException {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            for (String statement : statements) sql.execute(statement);
        }
    }

    /** Every row, in the form of the vectors. */
    private static Map<String, Object> rows(Path file) throws SQLException {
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

    /** The shared rows have made-up replay rules, because every compiler has its own. */
    private static EventSourcedProgramV1 withRules(EventSourcedProgramV1 program, String rules) {
        return (EventSourcedProgramV1) Proxy.newProxyInstance(EventSourcedJournalV2Test.class.getClassLoader(),
            new Class<?>[] {EventSourcedProgramV1.class}, (self, method, arguments) -> {
                if (method.getName().equals("replayRules")) return HexFormat.of().parseHex(rules);
                try { return method.invoke(program, arguments); }
                catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
            });
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void theFileHasTheRowsOfTheRustJournal(int index) throws Exception {
        Map<String, Object> stream = list(vectors.get("streams")).get(index);
        String key = (String) map(stream.get("stream")).get("key");
        Path file = fresh();
        List<Effect> sent = new CopyOnWriteArrayList<>();
        withJournal(file, (runtime, journal) -> {
            EventSourcedActorV1 owner = null;
            for (Map<String, Object> step : list(stream.get("steps"))) switch ((String) step.get("do")) {
                case "take" -> {
                    if (owner != null) owner.close();
                    EventSourcedProgramV1 program = index == 0 ? bank : step.get("event_type").equals(counter.eventType().text()) ? counter : firstCounter;
                    assertEquals(step.get("event_type"), program.eventType().text());
                    program = withRules(program, (String) step.get("replay_rules"));
                    long epoch = Long.parseLong((String) step.get("epoch"));
                    // Owners on one disk count up by one, and the shared epochs have gaps.
                    byte[] id = journal.stream(program.namespace(), program.actorType(), key);
                    assertEquals(stream.get("stream_id"), HexFormat.of().formatHex(id));
                    if (epoch > 1) {
                        if (owner == null) journal.take(id);
                        sql(file, "UPDATE streams SET epoch=" + (epoch - 1));
                    }
                    owner = EventSourcedActorV1.open(runtime, journal, key, program, sent::add);
                    assertEquals(Status.COMMITTED, get(owner.ready()).status());
                    assertEquals(epoch, owner.epoch());
                }
                case "snapshot" -> assertEquals(Status.COMMITTED, get(owner.save()).status());
                case "delivered" -> {
                    Effect effect = sent.stream().filter(e -> e.id().equals(step.get("effect_id"))).findFirst().orElseThrow();
                    assertEquals(List.of(step.get("operation_id"), step.get("position")), List.of(effect.operation(), "" + effect.position()));
                    assertEquals(Status.COMMITTED, get(owner.confirm(effect)).status());
                }
                default -> {
                    EventSourcedTypeV1 commands = EventSourcedTypeV1.parse((String) stream.get("command_type")), states = EventSourcedTypeV1.parse((String) stream.get("state_type"));
                    Reply reply = get(owner.submit((String) step.get("operation_id"), value(commands, step.get("command"))));
                    Map<String, Object> answer = map(step.get("answer"));
                    Status status = Status.valueOf((String) answer.get("status"));
                    boolean duplicate = (Boolean) answer.getOrDefault("duplicate", false);
                    assertEquals(new Reply(status, status == Status.COMMITTED && !duplicate ? value(states, step.get("state")) : null,
                        Long.parseLong((String) answer.getOrDefault("version", "0")), duplicate,
                        switch (status) { case FAULT -> "ArithmeticOverflowError"; case CONFLICT -> "OPERATION_CONFLICT"; case REFUSED -> answer.get("reason"); default -> ""; } + ""), reply);
                }
            }
            owner.close();
        });
        assertEquals(stream.get("rows"), rows(file));
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
             var found = db.createStatement().executeQuery("SELECT sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY type DESC,name")) {
            List<Object> schema = new ArrayList<>();
            while (found.next()) schema.add(found.getString(1));
            assertEquals(vectors.get("schema"), schema);
        }
    }

    /** Writes the shared rows without the code under test. */
    private Path load(Map<String, Object> stream) throws SQLException {
        Path file = fresh();
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("PRAGMA user_version=1");
            List<String> schema = new ArrayList<>();
            for (Object one : (List<?>) vectors.get("schema")) schema.add((String) one);
            schema.sort(Comparator.comparing(one -> !one.startsWith("CREATE TABLE")));
            for (String one : schema) sql.execute(one);
            for (var table : map(stream.get("rows")).entrySet()) for (Map<String, Object> row : list(table.getValue())) {
                try (var insert = db.prepareStatement("INSERT INTO " + table.getKey() + " VALUES(" + "?,".repeat(row.size() - 1) + "?)")) {
                    int at = 0;
                    for (var field : row.entrySet()) {
                        if (field.getValue() instanceof String text) {
                            if (field.getKey().equals("operation")) insert.setString(++at, text);
                            else insert.setLong(++at, Long.parseLong(text));
                        } else insert.setBytes(++at, HexFormat.of().parseHex((String) map(field.getValue()).get("blob")));
                    }
                    insert.execute();
                }
            }
        }
        return file;
    }

    @Test
    void takesOverAFileOfTheRustJournal() throws Exception {
        List<Map<String, Object>> streams = list(vectors.get("streams"));
        Path file = load(streams.get(0));
        List<Effect> sent = new CopyOnWriteArrayList<>();
        withJournal(file, (runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "account-42", bank, sent::add)) {
                assertEquals(committed(account("Zoë", 0), 5), get(owner.ready()));
                assertEquals(List.of(9L, 5L), List.of(owner.epoch(), owner.replayed()), "the saved state has other rules");
                assertEquals(List.of("op-7"), sent.stream().map(Effect::operation).toList());
                assertEquals(bank.effectType().value("", Map.of("amount", 70L, "balance", 0L, "owner", "Zoë")), sent.get(0).value());
                assertEquals(refused(2, true, "not enough money"), get(owner.submit("op-2", command("Withdraw", 5))));
                assertEquals(committed(account("Zoë", 4), 6), get(owner.submit("op-8", command("Deposit", 4))));
            }
        });
        assertEquals(list(map(streams.get(0).get("rows")).get("events")), list(rows(file).get("events")).subList(0, 5));
        withJournal(load(streams.get(1)), (runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "counter-1", firstCounter)) {
                assertEquals(committed(16L, 7), get(owner.ready()));
            }
        });
    }

    private static Object command(String name, long amount) { return bank.commandType().value(name, Map.of("amount", amount)); }
    private static Object account(String owner, long balance) { return bank.stateType().value("", Map.of("owner", owner, "balance", balance)); }

    /** Fails some commits, before or after they happen. */
    private static final class Failing extends EventSourcedJournalV2 {
        private volatile int lose, hide;
        Failing(Path file) { super(file, "tenant-a"); }
        @Override void commit() throws SQLException {
            if (lose > 0) { lose--; throw new SQLException("lost"); }
            super.commit();
            if (hide > 0) { hide--; throw new SQLException("hidden"); }
        }
    }

    @Test
    void aCommitWithAnUnknownOutcomeIsSettledBeforeTheAnswer() throws Exception {
        Path file = fresh();
        List<Effect> sent = new CopyOnWriteArrayList<>();
        try (Failing journal = new Failing(file); var runtime = new dev.oreslang.runtime.ActorRuntime()) {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                get(owner.submit("in", command("Deposit", 10)));
                for (int i = 0; i < 4; i++) {
                    if (i % 2 == 0) journal.lose = 1 + i / 2; else journal.hide = 1 + i / 2;
                    assertEquals(committed(account("", 9 - i), 3 + i), get(owner.submit("out-" + i, command("Withdraw", 1))));
                    // A retry is a retry, also if its own commit fails first.
                    journal.lose = 1;
                    assertEquals(again(2), get(owner.submit("in", command("Deposit", 10))));
                }
                journal.lose = 3;
                assertEquals(not(Status.OUTCOME_UNKNOWN, "COMMIT_FAILED"), get(owner.submit("lost", command("Withdraw", 1))));
                assertEquals(Status.UNAVAILABLE, get(owner.submit("next", command("Withdraw", 1))).status(), "the owner has stopped");
            }
            assertEquals(4, sent.size());
            sent.clear();
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                assertEquals(committed(account("", 6), 6), get(owner.ready()), "each was stored once");
                assertEquals(4, sent.size());
                assertEquals(committed(account("", 5), 7), get(owner.submit("lost", command("Withdraw", 1))));
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        // What a start says if it uses the saved state, and if it reads everything.
        "UPDATE events SET payload=x'00' WHERE sequence=5     | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE events SET schema=2 WHERE sequence=5          | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE events SET epoch=2 WHERE sequence=5           | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE events SET operation='other' WHERE sequence=5 | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE events SET payload='text' WHERE sequence=5    | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "DELETE FROM events WHERE sequence=5                  | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "DELETE FROM events WHERE sequence=4                  | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE streams SET head=4                            | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE streams SET head=6                            | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE streams SET digest=zeroblob(32)               | CORRUPT_JOURNAL | CORRUPT_JOURNAL",
        "UPDATE events SET payload=x'00' WHERE sequence=2     | -               | CORRUPT_JOURNAL",
        "DELETE FROM events WHERE sequence=2                  | -               | CORRUPT_JOURNAL",
        "UPDATE snapshots SET state=zeroblob(108)             | -               | -",
        "UPDATE snapshots SET sequence=2                      | -               | -",
    })
    void damagedDataStopsTheOwner(String damage, String saved, String everything) throws Exception {
        Path file = fresh();
        withJournal(file, (runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                get(owner.submit("a", 1L));
                get(owner.submit("b", 1000L));
                get(owner.save());
                get(owner.submit("c", -2L));
            }
        });
        sql(file, "DROP TRIGGER events_no_update", "DROP TRIGGER events_no_delete", damage);
        for (int factor : new int[] {1, 2}) withJournal(file, (runtime, journal) -> {
            String expected = factor == 1 ? saved : everything;
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(factor))) {
                assertEquals(expected == null ? committed(1003L * factor, 5) : not(Status.UNAVAILABLE, expected), get(owner.ready()));
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE TABLE command_v2_events(version INTEGER)", "PRAGMA user_version=1", "PRAGMA user_version=2"})
    void refusesAnotherKindOfFile(String statement) throws Exception {
        Path file = fresh();
        sql(file, statement);
        assertEquals("NOT_A_JOURNAL", assertThrows(EventSourcedJournalV2.JournalError.class,
            () -> new EventSourcedJournalV2(file, "tenant-a")).getMessage());
    }

    @Test
    void refusesARelativePathAndAnswersAfterClose() throws Exception {
        assertThrows(EventSourcedJournalV2.JournalError.class, () -> new EventSourcedJournalV2(Path.of("a.db"), "tenant-a"));
        Path file = fresh();
        try (var runtime = new dev.oreslang.runtime.ActorRuntime()) {
            var journal = new EventSourcedJournalV2(file, "tenant-a");
            var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1));
            get(owner.ready());
            journal.close();
            assertEquals(not(Status.UNAVAILABLE, "CLOSED"), get(owner.submit("a", 1L)));
            owner.close();
        }
        assertFalse(Files.exists(Path.of(file + "-wal")), "a clean close leaves one file");
    }
}
