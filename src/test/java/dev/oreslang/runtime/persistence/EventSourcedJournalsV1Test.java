package dev.oreslang.runtime.persistence;

import static dev.oreslang.runtime.persistence.EventSourcedTestKit.compile;
import static dev.oreslang.runtime.persistence.EventSourcedTestKit.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.JournalError;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Part;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Receipt;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Settled;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.TransactionName;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Transfers between event-sourced actors that live in different journals. The cases and the
 * stored values are those of atto-source.llvm (tests/event_sourced_journals_v1.test.mjs).
 */
@Timeout(120)
final class EventSourcedJournalsV1Test {
    private static EventSourcedProgramV1 bank;
    @TempDir static Path programs;
    @TempDir Path folder;
    private int files;

    @BeforeAll
    static void prepare() throws Exception { bank = compile(programs, resource("bank_account.atto")); }

    /** A and A2 live in the first of three journals, B and B2 in the second one, and C in the third one. */
    private static final String A = "k0", A2 = "k3", B = "k2", B2 = "k4", C = "k1";
    private static final String DONE = list("committed", ""), POOR = list("refused", "", "0", "insufficient funds"), CONFLICT = list("conflict", "");

    private static String list(String... items) { return String.join("", Arrays.stream(items).map(EventSourcedCallsV1::item).toList()); }
    private static String account(String key, String... command) {
        List<String> all = new ArrayList<>(List.of("demo.bank", "BankAccount.account", key));
        all.addAll(List.of(command));
        return list(all.toArray(String[]::new));
    }
    private static String deposit(String key, long amount) { return account(key, "2", "" + amount); }
    private static String withdraw(String key, long amount) { return account(key, "3", "" + amount); }

    private List<Path> three() { return IntStream.range(0, 3).mapToObj(i -> folder.toAbsolutePath().resolve(++files + ".db")).toList(); }

    /** One running program. Closing it stores nothing, so for the files it is the same as a crash. */
    private final class Bank implements AutoCloseable {
        /** The step at which the program ends. */
        volatile String stop = "";
        /** This many commits end with an error after they are stored, and this many good ones come first. */
        volatile int failures, skipped;
        /** The promise or cancellation from now that fails. */
        volatile int busy;
        final List<EventSourcedJournalV2> all = new ArrayList<>();
        final ActorRuntime runtime = new ActorRuntime();
        final EventSourcedJournalsV1 journals;
        final EventSourcedCallsV1 calls;

        final class Journal extends EventSourcedJournalV2 {
            private final boolean open;
            Journal(Path file) {
                super(file, "default", all.isEmpty() ? null : all.get(0));
                open = true;
            }
            @Override void commit() throws SQLException {
                super.commit();
                if (!open || failures == 0) return;
                if (skipped > 0) { skipped--; return; }
                failures--;
                throw new SQLException("hidden");
            }
            private void ask() { if (busy > 0 && --busy == 0) throw new JournalError("NO_MAJORITY"); }
            @Override Settled prepare(Part part, byte[] home) { ask(); return super.prepare(part, home); }
            @Override Receipt cancel(byte[] stream, long epoch, TransactionName name, byte[] reply) { ask(); return super.cancel(stream, epoch, name, reply); }
        }

        Bank(List<Path> files, String... keys) throws Exception {
            for (Path file : files) all.add(new Journal(file));
            journals = new EventSourcedJournalsV1(all, (step, operation) -> { if (step.equals(stop)) throw new IllegalStateException("stopped"); });
            calls = new EventSourcedCallsV1(journals, List.of(bank), 1024);
            for (String key : keys) {
                assertEquals(DONE, submit("open", account(key, "1", key)));
                assertEquals(DONE, submit("first", deposit(key, 100)));
            }
        }
        CompletableFuture<String> send(String request) { return calls.call(runtime, request).toCompletableFuture(); }
        String submit(String operation, String command) throws Exception { return send(list("submit", operation, command)).get(30, TimeUnit.SECONDS); }
        String commit(String operation, String... commands) throws Exception {
            List<String> all = new ArrayList<>(List.of("commit", operation));
            all.addAll(List.of(commands));
            return send(list(all.toArray(String[]::new))).get(30, TimeUnit.SECONDS);
        }
        int finishOpen() throws Exception { return all.get(0).async(() -> journals.finishOpen(64)).toCompletableFuture().get(30, TimeUnit.SECONDS); }
        @Override public void close() { calls.close(); runtime.close(); }
    }

    private interface Row { void read(java.sql.ResultSet row) throws SQLException; }
    private static void query(Path file, String sql, Row each) throws SQLException {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
            while (rows.next()) each.read(rows);
        }
    }

    /** Added up from the events alone. */
    private static Map<String, Long> balances(List<Path> files) throws SQLException {
        Map<String, Long> out = new TreeMap<>();
        for (int i = 0; i < files.size(); i++) {
            int journal = i;
            query(files.get(i), "SELECT stream, kind, payload FROM events ORDER BY stream, sequence", row -> {
                String stream = new String(row.getBytes(1), StandardCharsets.ISO_8859_1), key = stream.substring(stream.lastIndexOf('k'));
                long amount = row.getInt(2) == 2 || row.getInt(2) == 3 ? ByteBuffer.wrap(row.getBytes(3)).getLong() : 0;
                assertTrue(out.merge(key, row.getInt(2) == 2 ? amount : -amount, Long::sum) >= 0, "an account was below zero");
                if (files.size() == 3) assertEquals(List.of(A, A2).contains(key) ? 0 : List.of(B, B2).contains(key) ? 1 : 2, journal);
            });
        }
        return out;
    }
    private static List<String> promises(List<Path> files) throws SQLException {
        List<String> out = new ArrayList<>();
        for (Path file : files) query(file, "SELECT hex(digest) FROM prepared", row -> out.add(row.getString(1).toLowerCase()));
        return out;
    }

    @Test
    void whatIsStoredIsWhatLlvmStores() throws Exception {
        List<Path> files = three();
        try (Bank one = new Bank(files, A, B)) {
            assertEquals(List.of(0, 2, 1, 0, 1, 1, 0, 1, 0, 2, 1, 2),
                IntStream.range(0, 12).mapToObj(i -> one.journals.place("demo.bank", "BankAccount.account", "k" + i)).toList());
            one.stop = "after-prepare";
            assertTrue(one.commit("t", withdraw(A, 5), deposit(B, 5)).startsWith("7:unknown"));
        }
        // It covers the stream, the operation, the request, the version, the home and the change.
        assertEquals(List.of("1b793bf2b5b491b37bd09ced21d5f88c8ebac42015f02f54205d4b40b1a93f48"), promises(files));
        try (Bank next = new Bank(files)) { assertEquals(DONE, next.commit("t", withdraw(A, 5), deposit(B, 5))); }
        for (Path file : files.subList(0, 2)) {
            List<String> stored = new ArrayList<>();
            query(file, "SELECT operation, hex(request), hex(reply) FROM operations WHERE operation NOT IN ('open', 'first') ORDER BY operation DESC",
                row -> stored.add(row.getString(1) + " " + row.getString(2).toLowerCase() + " " + row.getString(3)));
            assertEquals(List.of("t 58408813aa24a9d9e3aa2db312742bf87d29d6991babd75b8a78af4f4af969e5 05",
                "attempt 2147c7897b7232aa0a5187774fc03d16af5cf899c6d7c18a4cd9285ca1d56782 b124e1f860299604ff787c991c31e9994517ced4789d5c74b6d900883ac446fa 01"), stored);
        }
    }

    @Test
    void aTransferIsDoneOnceOrNotAtAll() throws Exception {
        List<Path> files = three();
        String[] wrong = {withdraw(C, 141), deposit(A, 1), deposit(B, 0)};
        String refused = list("refused", "", "0", "insufficient funds", "2", "the amount must be positive");
        try (Bank one = new Bank(files, A, B, C)) {
            assertEquals(DONE, one.commit("t1", withdraw(A, 70), deposit(B, 30), deposit(C, 40)));
            assertEquals(DONE, one.commit("t1", deposit(C, 40), deposit(B, 30), withdraw(A, 70)));
            assertEquals(Map.of(A, 30L, B, 130L, C, 140L), balances(files));
            // The first actor that is asked is not always the home.
            for (int i = 0; i < 2; i++) assertEquals(refused, one.commit("t2", wrong));
            assertEquals(list("refused", "", "0", "the amount must be positive", "2", "insufficient funds"), one.commit("t2", wrong[2], wrong[1], wrong[0]));
            // That answer is for good, also when the money is there later.
            assertEquals(DONE, one.submit("more", deposit(C, 1)));
            assertEquals(refused, one.commit("t2", wrong));
        }
        try (Bank next = new Bank(files)) {
            assertEquals(DONE, next.commit("t1", withdraw(A, 70), deposit(B, 30), deposit(C, 40)));
            assertEquals(refused, next.commit("t2", wrong));
            assertEquals(Map.of(A, 30L, B, 130L, C, 141L), balances(files));
            assertEquals(List.of(), promises(files));
        }
    }

    @Test
    void anOperationIdIsForOneRequestInEveryActor() throws Exception {
        List<Path> files = three();
        try (Bank one = new Bank(files, A, B, C)) {
            assertEquals(DONE, one.commit("t", withdraw(A, 1), deposit(B, 1)));
            for (String[] other : new String[][] {{withdraw(A, 2), deposit(B, 2)}, {withdraw(B, 1), deposit(A, 1)}, {withdraw(A, 1), deposit(C, 1)}, {withdraw(B, 1), deposit(C, 1)}})
                for (int i = 0; i < 3; i++) assertEquals(CONFLICT, one.commit("t", other));
            for (String key : List.of(A, B)) assertEquals(CONFLICT, one.submit("t", deposit(key, 1)));
            // Only the second one knows the ID.
            for (String[] pair : new String[][] {{A, B}, {A, C}, {B, C}}) {
                String id = "s-" + pair[0] + pair[1];
                assertEquals(DONE, one.submit(id, deposit(pair[1], 1)));
                for (int i = 0; i < 3; i++) assertEquals(CONFLICT, one.commit(id, withdraw(pair[0], 1), deposit(pair[1], 1)));
            }
            // A refusal counts too.
            assertEquals(POOR, one.commit("r", withdraw(A, 1000), deposit(B, 1000)));
            for (String key : List.of(A, B)) assertEquals(CONFLICT, one.submit("r", deposit(key, 1)));
            assertEquals(Map.of(A, 99L, B, 102L, C, 102L), balances(files));
            assertEquals(list("fault", "command 2: SAME_ACTOR_TWICE"), one.commit("same", deposit(A, 1), deposit(B, 1), deposit(A, 1)));
            assertEquals(list("fault", "command 0: INVALID_COMMAND: INVALID_NAME"), one.commit("x".repeat(129), withdraw(A, 1), deposit(B, 1)));
            assertEquals(DONE, one.commit("after", withdraw(A, 1), deposit(B, 1)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"before-prepare", "after-prepare", "before-decision", "after-decision", "after-follow"})
    void stoppedAtEveryStepAndThenAnotherActorComesFirst(String step) throws Exception {
        boolean decided = step.equals("after-decision") || step.equals("after-follow");
        for (String first : List.of("repeat", "home", "other", "nobody")) for (long amount : new long[] {60, 101}) {
            if (amount == 101 && !step.endsWith("decision")) continue; // A refusal has no other steps.
            String where = step + ", " + first + ", " + amount;
            List<Path> files = three();
            String[] transfer = {deposit(B, amount - 1), deposit(C, 1), withdraw(A, amount)};
            try (Bank one = new Bank(files, A, B, C)) {
                one.stop = step;
                assertTrue(one.commit("t", transfer).startsWith("7:unknown"), where);
            }
            int waiting = amount == 60 && !List.of("before-prepare", "after-follow").contains(step) ? 2 : 0;
            assertEquals(waiting, promises(files).size(), where);
            boolean moved = amount == 60 && decided, empty = first.equals("home") && !decided; // The home paid something else in between.
            String answer = amount == 101 || empty ? list("refused", "", "2", "insufficient funds") : DONE;
            try (Bank next = new Bank(files)) {
                if (first.equals("home")) assertEquals(moved ? POOR : DONE, next.submit("now", withdraw(A, 41)), where);
                if (first.equals("other")) {
                    assertEquals(moved ? DONE : POOR, next.submit("now", withdraw(B, 101)), where);
                    assertEquals(waiting / 2, promises(files).size(), where);
                }
                if (first.equals("nobody")) for (String key : List.of(A, B, C)) assertEquals(POOR, next.submit("look", withdraw(key, 1000)), where);
                else {
                    for (int i = 0; i < 2; i++) assertEquals(answer, next.commit("t", transfer), where);
                    for (String key : List.of(A, B, C)) assertEquals(CONFLICT, next.submit("t", deposit(key, 50)), where);
                }
            }
            Map<String, Long> all = balances(files);
            boolean yes = first.equals("nobody") ? moved : answer.equals(DONE);
            long spent = first.equals("home") && !moved ? 41 : first.equals("other") && moved ? 101 : 0;
            assertEquals(300 - spent, all.values().stream().mapToLong(Long::longValue).sum(), where);
            assertEquals(yes ? 101 : 100, all.get(C), where);
            assertEquals((yes ? 40 : 100) - (first.equals("home") && !moved ? 41 : 0), all.get(A), where);
            assertEquals(List.of(), promises(files), where);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"after-prepare", "before-decision", "after-decision"})
    void anOpenTransferEndsAlthoughNobodyAsksForItsActors(String step) throws Exception {
        for (boolean busy : new boolean[] {false, true}) {
            List<Path> files = three();
            try (Bank one = new Bank(files, A, B, C)) {
                one.stop = step;
                assertTrue(one.commit("t", withdraw(A, 61), deposit(B, 60), deposit(C, 1)).startsWith("7:unknown"));
            }
            try (Bank next = new Bank(files)) {
                if (busy) assertEquals(POOR, next.submit("now", withdraw(A, 1000))); // It has the home open.
                // The first look could have found a transfer that is still going on.
                assertEquals(List.of(0, 2), List.of(next.finishOpen(), promises(files).size()));
                assertEquals(List.of(2, 0), List.of(next.finishOpen(), promises(files).size()));
                assertEquals(step.equals("after-decision") ? Map.of(A, 39L, B, 160L, C, 101L) : Map.of(A, 100L, B, 100L, C, 100L), balances(files));
                assertEquals(0, next.finishOpen());
                // And a repeat gets the answer that holds.
                assertEquals(DONE, next.commit("t", withdraw(A, 61), deposit(B, 60), deposit(C, 1)));
                assertEquals(Map.of(A, 39L, B, 160L, C, 101L), balances(files));
            }
        }
    }

    @Test
    void afterATryThatWasGivenUpEveryActorStillKnowsTheOperationId() throws Exception {
        String id = "t".repeat(128); // the longest
        for (long amount : new long[] {3, 101}) for (int step = 1; step <= (amount == 3 ? 3 : 4); step++) {
            // One of them cannot promise, or store that the answer is no. In between, nobody has changed.
            try (Bank one = new Bank(three(), A, B, B2, C)) {
                String[] transfer = {withdraw(A, amount), deposit(B, amount - 2), deposit(B2, 1), deposit(C, 1)};
                one.busy = step;
                String answer = one.commit(id, transfer);
                assertTrue(answer.startsWith("11:unavailable") && answer.endsWith("NO_MAJORITY"), answer);
                for (int i = 0; i < 2; i++) assertEquals(amount == 3 ? DONE : POOR, one.commit(id, transfer));
                for (String key : List.of(A, B, B2, C)) assertEquals(CONFLICT, one.submit(id, deposit(key, 50)));
            }
        }
        // An actor that had not heard of it has used the ID. Then that came first.
        for (long amount : new long[] {3, 101}) {
            List<Path> files = three();
            try (Bank one = new Bank(files, A, B, C)) {
                String[] transfer = {withdraw(A, amount), deposit(B, amount - 1), deposit(C, 1)};
                one.busy = amount == 3 ? 2 : 3;
                assertTrue(one.commit(id, transfer).startsWith("11:unavailable"));
                assertEquals(DONE, one.submit(id, deposit(C, 50)));
                for (int i = 0; i < 3; i++) assertEquals(CONFLICT, one.commit(id, transfer));
                assertEquals(Map.of(A, 100L, B, 100L, C, 150L), balances(files));
            }
        }
    }

    @Test
    void aDiskWriteThatFailsLeavesNoHalfTransferAndNoWrongAnswer() throws Exception {
        TreeSet<String> words = new TreeSet<>();
        for (int skipped = 0; skipped < 11; skipped++) for (int times : new int[] {1, 3, 1000}) { // Up to three tries hide an error.
            List<Path> files = three();
            try (Bank one = new Bank(files, A, B, B2, C)) {
                String[] transfer = {withdraw(A, 3), deposit(B, 1), deposit(B2, 1), deposit(C, 1)};
                one.skipped = skipped;
                one.failures = times;
                String answer = one.commit("t", transfer);
                one.failures = 0;
                words.add(answer.substring(0, answer.indexOf(':', 3)).replaceAll("[0-9:]", ""));
                long now = balances(files).get(A);
                if (answer.equals(DONE)) assertEquals(97, now);
                else if (answer.startsWith("11:unavailable")) assertEquals(100, now);
                else assertTrue(answer.startsWith("7:unknown"), answer);
                assertEquals(DONE, one.commit("t", transfer));
                assertEquals(Map.of(A, 97L, B, 101L, B2, 101L, C, 101L), balances(files));
                assertEquals(List.of(), promises(files));
                // The memory of the program agrees with the files.
                assertEquals(POOR, one.submit("rest", withdraw(A, 98)));
                assertEquals(DONE, one.submit("all", withdraw(C, 101)));
            }
        }
        assertEquals(new TreeSet<>(List.of("committed", "unavailable", "unknown")), words);
    }

    @Test
    void severalJournalsGiveTheAnswersOfOne() throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        List<String> keys = List.of(A, A2, B, B2, C), requests = new ArrayList<>(keys.stream().map(key -> list("submit", "open", account(key, "1", key))).toList());
        for (int i = 0; i < 300; i++) {
            List<String> some = new ArrayList<>(keys);
            Collections.shuffle(some, random);
            int kind = random.nextInt(10);
            if (kind == 0) { requests.add(requests.get(random.nextInt(requests.size()))); continue; } // a repeat
            boolean alone = kind == 2 || kind == 3;
            List<String> all = new ArrayList<>(List.of(alone ? "submit" : "commit", "" + (kind == 1 ? random.nextInt(i + 1) : i))); // or often a conflict
            for (String key : some.subList(0, alone ? 1 : 1 + random.nextInt(4))) all.add(switch (random.nextInt(3)) {
                case 0 -> deposit(key, 1 + random.nextInt(9));
                case 1 -> withdraw(key, 1 + random.nextInt(20));
                default -> deposit(key, 0);
            });
            requests.add(list(all.toArray(String[]::new)));
        }
        List<Path> files = three(), one = three().subList(0, 1);
        List<String> expected = new ArrayList<>(), answers = new ArrayList<>();
        try (Bank single = new Bank(one); Bank several = new Bank(files)) {
            for (String request : requests) expected.add(single.send(request).get(30, TimeUnit.SECONDS));
            for (int at = 0; at < requests.size(); ) { // Some of them at once
                int end = Math.min(requests.size(), at + 1 + random.nextInt(12));
                for (var answer : requests.subList(at, end).stream().map(several::send).toList()) answers.add(answer.get(30, TimeUnit.SECONDS));
                at = end;
            }
        }
        assertEquals(expected, answers, "seed " + seed);
        for (String word : List.of("committed", "refused", "conflict")) assertTrue(expected.stream().anyMatch(answer -> answer.contains(":" + word)), word);
        assertEquals(balances(one), balances(files), "seed " + seed);
        assertEquals(List.of(), promises(files));
    }

    @Test
    void eachJournalKnowsItsNumber() throws Exception {
        List<Path> files = three();
        for (int i = 0; i < 2; i++) try (var all = new EventSourcedJournalsV1(files, "default")) { all.number(); }
        List<Path> other = List.of(files.get(1), files.get(0), files.get(2));
        for (List<Path> wrong : List.of(other, files.subList(0, 2), files.subList(0, 1))) try (var all = new EventSourcedJournalsV1(wrong, "default")) {
            assertEquals("JOURNAL_ORDER: this is not journal 1 of " + wrong.size(), assertThrows(JournalError.class, all::number).getMessage());
        }
        // A program that knows of only one would start an account again that lives in another one.
        assertEquals("ONE_OF_SEVERAL_JOURNALS", assertThrows(JournalError.class, () -> new EventSourcedJournalV2(files.get(0), "default")).getMessage());
        Path alone = three().get(0);
        try (var one = new EventSourcedJournalsV1(List.of(alone), "default")) { one.number(); }
        try (var all = new EventSourcedJournalsV1(List.of(alone, three().get(0)), "default")) {
            assertEquals("JOURNAL_ORDER: a journal with actors cannot become one of several", assertThrows(JournalError.class, all::number).getMessage());
        }
    }
}
