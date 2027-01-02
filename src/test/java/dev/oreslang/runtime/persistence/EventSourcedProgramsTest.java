package dev.oreslang.runtime.persistence;

import static dev.oreslang.runtime.persistence.EventSourcedTestKit.copySqlite;
import static dev.oreslang.runtime.persistence.EventSourcedTestKit.java;
import static dev.oreslang.runtime.persistence.EventSourcedTestKit.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.launcher.OresMain;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Atto programs that send commands to their own event-sourced actors, on a real
 * journal. The programs and the expected answers are those of atto-source.llvm
 * (tests/event_sourced_program_v1.test.mjs).
 */
class EventSourcedProgramsTest {
    @TempDir static Path folder;
    private static int files;

    @BeforeAll
    static void library() throws IOException { copySqlite(folder); }

    private static synchronized Path fresh(String suffix) { return folder.resolve(++files + suffix); }

    /** A copy of the programs, so that a test can change a file. */
    private static Path program(String file, Map<String, String> change) throws IOException {
        Path copy = Files.createDirectory(fresh(".package"));
        for (String each : List.of("answers.atto", "bank_account.atto", "looks.atto", "many.atto", "reads.atto", "transfers.atto", "waits.atto"))
            Files.writeString(copy.resolve(each), resource("programs/" + each));
        for (var each : change.entrySet()) Files.writeString(copy.resolve(each.getKey()), each.getValue());
        return copy.resolve(file);
    }

    record Result(int code, List<String> lines, String errors) {}

    /** When to kill a program: some time after it has printed a number of lines. */
    record Kill(int lines, long afterMillis) {}

    private static Result start(Path program, Kill kill, String... options) throws Exception {
        List<String> arguments = new ArrayList<>(List.of(options));
        arguments.add(program.toString());
        Process process = java(folder, OresMain.class, arguments.toArray(String[]::new)).start();
        try (var errors = process.errorReader(StandardCharsets.UTF_8); var output = process.inputReader(StandardCharsets.UTF_8)) {
            // Java writes warnings of its own there.
            var said = CompletableFuture.supplyAsync(() -> String.join("\n", errors.lines().filter(line -> line.startsWith("oreslang")).toList()));
            List<String> lines = new ArrayList<>();
            if (kill != null && kill.lines() == 0) killLater(process, kill);
            for (String line; (line = output.readLine()) != null; ) {
                lines.add(line);
                if (kill != null && lines.size() == kill.lines()) killLater(process, kill);
            }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "it has closed its output and still runs");
            return new Result(process.exitValue(), lines, said.get(10, TimeUnit.SECONDS));
        } finally {
            process.destroyForcibly();
        }
    }

    // Process.destroyForcibly also closes the output, and then the last lines are lost.
    private static void killLater(Process process, Kill kill) {
        CompletableFuture.delayedExecutor(kill.afterMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> process.toHandle().destroyForcibly());
    }

    private static final int KILLED = 128 + 9;

    record Stored(List<Long> balances, long operations, long half) {}

    /** The balances, added up from the stored events alone. Null if the file has no tables yet. */
    private static Stored stored(Path file) throws SQLException {
        if (!Files.exists(file)) return null;
        // Like a program that starts, this also finishes what a killed one left in the file.
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("BEGIN");
            try (var tables = sql.executeQuery("SELECT count(*) FROM sqlite_master WHERE name='operations'")) {
                if (tables.getInt(1) == 0) return null;
            }
            Map<String, Long> balances = new HashMap<>();
            try (var events = sql.executeQuery("SELECT hex(stream), kind, payload FROM events ORDER BY sequence")) {
                while (events.next()) {
                    int kind = events.getInt(2);
                    long amount = kind == 2 || kind == 3 ? ByteBuffer.wrap(events.getBytes(3)).getLong() : 0;
                    assertTrue(balances.merge(events.getString(1), kind == 2 ? amount : -amount, Long::sum) >= 0,
                            "an account was below zero");
                }
            }
            return new Stored(balances.values().stream().sorted().toList(), number(sql, "SELECT count(*) FROM operations WHERE operation NOT IN ('place', 'no transaction')"),
                    number(sql, "SELECT count(*) FROM (SELECT operation, request FROM operations"
                            + " WHERE operation LIKE 'transfer-%' GROUP BY operation, request HAVING count(*) <> 2)"));
        }
    }

    private static long number(java.sql.Statement sql, String query) throws SQLException {
        try (var row = sql.executeQuery(query)) { return row.getLong(1); }
    }

    /** What transfers.atto prints, computed without it, the balances at the end, and what looks.atto prints after each step. */
    private static final List<String> LINES = new ArrayList<>(), STEPS = new ArrayList<>(List.of("has 0 0 0 0", "has 100 0 0 0", "has 100 100 0 0", "has 100 100 100 0", "has 100 100 100 100"));
    private static final List<Long> BALANCES;
    static {
        long[] balance = {100, 100, 100, 100};
        for (int i = 0; i < 4; i++) LINES.addAll(List.of("open " + i + " committed", "first " + i + " committed"));
        for (int i = 0; i < 40; i++) {
            int from = i % 4, to = (from + 1 + i % 3) % 4, amount = i * 37 % 90 + 1;
            if (amount > balance[from]) {
                LINES.add("transfer " + i + " refused 0 insufficient funds");
                continue;
            }
            balance[from] -= amount;
            balance[to] += amount;
            LINES.add("transfer " + i + " committed");
            STEPS.add("has " + balance[0] + " " + balance[1] + " " + balance[2] + " " + balance[3]);
        }
        BALANCES = java.util.Arrays.stream(balance).sorted().boxed().toList();
    }

    @Test
    void eachKindOfAnswer() throws Exception {
        assertEquals(new Result(0, List.of("committed", "committed", "committed", "conflict",
                "refused 0:insufficient funds 1:the amount must be positive", "fault command 1: SAME_ACTOR_TWICE",
                "fault INVALID_TRANSACTION", "committed", "refused 0:the account is closed"), ""),
                start(program("answers.atto", Map.of()), null, "--journal", fresh(".db").toString()));
    }

    @Test
    void aRepeatGivesTheSameAnswersAndChangesNothing() throws Exception {
        assertTrue(LINES.size() == 48 && LINES.stream().anyMatch(line -> line.contains("refused")));
        Path file = fresh(".db"), program = program("transfers.atto", Map.of());
        for (int round = 0; round < 2; round++) {
            assertEquals(new Result(0, LINES, ""), start(program, null, "--journal", file.toString()));
            assertEquals(new Stored(BALANCES, 88, 0), stored(file));
        }
    }

    interface Round { void run(Random random) throws Exception; }

    /** Starting Java takes most of the time, so four rounds run at once, each with its own journal. */
    private static void rounds(long seed, Round round) {
        var running = java.util.stream.IntStream.range(0, 4).mapToObj(i -> CompletableFuture.runAsync(() -> {
            try { round.run(new Random(seed + i)); } catch (Exception error) { throw new AssertionError("seed " + seed, error); }
        }, task -> new Thread(task, "round").start())).toList();
        CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).join();
    }

    @Test
    void killedAtRandomMomentsItNeverLosesRepeatsOrHalvesATransfer() throws Exception {
        Path program = program("transfers.atto", Map.of());
        long seed = System.nanoTime();
        rounds(seed, random -> {
            int kills = 0;
            // A fast computer finishes after a few kills, and then starts over with a new journal.
            for (int journals = 0; kills < 3; journals++) {
                assertTrue(journals < 20, "only " + kills + " kills");
                Path file = fresh(".db");
                long most = 0;
                for (int seen = 0, runs = 0; seen < LINES.size(); runs++) {
                    // While it starts and repeats old steps, or in the middle of new ones.
                    Kill kill = runs % 4 == 3 ? new Kill(0, 200 + random.nextInt(1500)) : new Kill(seen + 1 + random.nextInt(8), random.nextInt(4));
                    Result result = start(program, kill, "--journal", file.toString());
                    if (result.code() == KILLED) kills++;
                    else assertEquals(0, result.code(), result.errors());
                    int got = result.lines().size();
                    assertEquals(LINES.subList(0, got), result.lines(), "every answer stays the same, seed " + seed);
                    seen = Math.max(seen, got);
                    Stored now = stored(file);
                    if (now == null) continue;
                    assertTrue(now.operations() >= most, "an operation is lost, seed " + seed);
                    most = now.operations();
                    whole(now, seed);
                }
                assertEquals(new Result(0, LINES, ""), start(program, null, "--journal", file.toString()));
                assertEquals(new Stored(BALANCES, 88, 0), stored(file));
            }
        });
    }

    private static void whole(Stored now, long seed) {
        assertEquals(0, now.half(), "one account has the transfer and the other one does not, seed " + seed);
        // Each account gets its first 100 in a step of its own.
        assertEquals(0, now.balances().stream().mapToLong(Long::longValue).sum() % 100,
                "money appeared or disappeared, seed " + seed);
    }

    @Test
    void manyTransfersAtOnceKilledAtRandomMoments() throws Exception {
        Path program = program("many.atto", Map.of());
        List<Long> balances = new ArrayList<>(Collections.nCopies(32, 30L));
        balances.addAll(Collections.nCopies(32, 70L));
        long seed = System.nanoTime();
        rounds(seed, random -> {
            long begin = System.nanoTime();
            assertEquals(new Result(0, List.of("ended"), ""), start(program, null, "--journal", fresh(".db").toString()));
            long whole = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin), most = 0;
            Path file = fresh(".db");
            for (int kills = 0, tries = 0; kills < 3; tries++) {
                assertTrue(tries < 20, "only " + kills + " kills");
                boolean anew = most == 0;
                begin = System.nanoTime();
                Result result = start(program, new Kill(0, (long) (whole * (0.3 + random.nextDouble() * 0.6))), "--journal", file.toString());
                if (result.code() == KILLED) kills++;
                Stored now = stored(file);
                if (now == null) continue;
                assertTrue(now.operations() >= most, "an operation is lost, seed " + seed);
                most = now.operations();
                whole(now, seed);
                if (result.code() == 0) {
                    // The first run can be much slower than the later ones, and then every kill comes too late.
                    if (anew) whole = Math.min(whole, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
                    file = fresh(".db");
                    most = 0;
                }
            }
            assertEquals(new Result(0, List.of("ended"), ""), start(program, null, "--journal", file.toString()));
            assertEquals(new Stored(balances, 32 * 21, 0), stored(file));
        });
    }

    @Test
    void twoRunningProgramsShareTheActors() throws Exception {
        Path file = fresh(".db"), program = program("transfers.atto", Map.of());
        var other = CompletableFuture.supplyAsync(() -> {
            try { return start(program, null, "--journal", file.toString()); } catch (Exception error) { throw new AssertionError(error); }
        });
        // They take the actors from each other all the time, and neither of them notices.
        assertEquals(new Result(0, LINES, ""), start(program, null, "--journal", file.toString()));
        assertEquals(new Result(0, LINES, ""), other.get(60, TimeUnit.SECONDS));
        assertEquals(new Stored(BALANCES, 88, 0), stored(file));
    }

    private static String[] journals(Path... files) {
        return java.util.Arrays.stream(files).flatMap(file -> java.util.stream.Stream.of("--journal", file.toString())).toArray(String[]::new);
    }
    /** The balances in all files together. */
    private static List<Long> balances(Path... files) throws SQLException {
        List<Long> all = new ArrayList<>();
        for (Path file : files) all.addAll(stored(file).balances());
        Collections.sort(all);
        return all;
    }

    @Test
    void theActorsCanLiveInSeveralJournalsInAFixedOrder() throws Exception {
        Path program = program("transfers.atto", Map.of());
        Path[] files = {fresh(".db"), fresh(".db"), fresh(".db")};
        long seed = System.nanoTime();
        Random random = new Random(seed);
        for (int kills = 0, seen = 0; seen < LINES.size(); ) {
            Result result = start(program, kills < 4 ? new Kill(seen + 1, random.nextInt(20)) : null, journals(files));
            if (result.code() == KILLED) kills++;
            else assertEquals(0, result.code(), result.errors());
            assertEquals(LINES.subList(0, result.lines().size()), result.lines(), "seed " + seed);
            seen = Math.max(seen, result.lines().size());
        }
        assertEquals(new Result(0, LINES, ""), start(program, null, journals(files)));
        assertEquals(BALANCES, balances(files));
        assertTrue(java.util.Arrays.stream(files).filter(file -> {
            try { return !stored(file).balances().isEmpty(); } catch (SQLException error) { throw new AssertionError(error); }
        }).count() > 1, "they are all in one file");
        refusedStart(start(program, null, journals(files[1], files[2], files[0])), "cannot use the journals: JOURNAL_ORDER: this is not journal 1 of 3");
        refusedStart(start(program, null, journals(files[0])), "JOURNAL_ORDER: this is not journal 1 of 1");
        assertEquals(BALANCES, balances(files));
    }

    @Test
    void aTransferThatAKilledProgramLeftOpenEndsWhileAnotherProgramRuns() throws Exception {
        Path program = program("transfers.atto", Map.of()), idle = program("waits.atto", Map.of());
        long seed = System.nanoTime();
        Random random = new Random(seed);
        Path[] files = {};
        for (int tries = 0, seen = LINES.size(); files.length == 0 || open(files) == 0; tries++) {
            assertTrue(tries < 60, "no transfer was open after a kill, seed " + seed);
            if (seen == LINES.size()) { // All are done, so begin again.
                files = new Path[] {fresh(".db"), fresh(".db"), fresh(".db")};
                seen = 8;
            }
            seen = Math.max(seen, start(program, new Kill(seen + 1, random.nextInt(8)), journals(files)).lines().size());
        }
        List<String> arguments = new ArrayList<>(List.of(journals(files)));
        arguments.add(idle.toString());
        Process running = java(folder, OresMain.class, arguments.toArray(String[]::new)).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertEquals("ready", running.inputReader().readLine());
            for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25); open(files) > 0; Thread.sleep(100))
                assertTrue(System.nanoTime() < end, "it is still open");
            assertTrue(running.isAlive());
        } finally { running.destroyForcibly().waitFor(); }
        assertEquals(new Result(0, LINES, ""), start(program, null, journals(files)));
        assertEquals(BALANCES, balances(files).subList(1, 5), "after the account of the other program, which has nothing");
    }

    @Test
    void accountsThatAreReadTogetherAreFromOneMoment() throws Exception {
        Path program = program("reads.atto", Map.of());
        for (Path[] files : new Path[][] {{fresh(".db")}, {fresh(".db"), fresh(".db"), fresh(".db")}})
            for (String first : List.of("3  false", "3 Zoë 7:x false"))
                assertEquals(new Result(0, List.of(first, "Zoë 7:x 50 50"), ""), start(program, null, journals(files)));
    }

    @Test
    void anotherProgramNeverSeesHalfOfATransferAlsoIfTheFirstOneIsKilled() throws Exception {
        Path program = program("transfers.atto", Map.of()), reader = program("looks.atto", Map.of());
        long seed = System.nanoTime();
        rounds(seed, random -> {
            // On a busy computer, one of them can be done before the other one has begun. Then begin again.
            for (int tries = 0, most = 0; most < 3; tries++) {
                assertTrue(tries < 10, "they never ran at the same time, seed " + seed);
                Path[] files = random.nextBoolean() ? new Path[] {fresh(".db")} : new Path[] {fresh(".db"), fresh(".db"), fresh(".db")};
                var writer = CompletableFuture.runAsync(() -> {
                    try {
                        for (int lines = 3; start(program, lines < 48 ? new Kill(lines, random.nextInt(20)) : null, journals(files)).code() == KILLED; ) lines += 9;
                    } catch (Exception error) { throw new AssertionError(error); }
                }, task -> new Thread(task, "writer").start());
                var seen = new java.util.HashSet<String>();
                int at = 0;
                do {
                    Result result = start(reader, null, journals(files));
                    assertEquals(new Result(0, result.lines(), ""), result);
                    assertEquals(100, result.lines().size());
                    for (String line : result.lines()) {
                        // As after one of the steps, and never after an earlier one than before.
                        int now = at + STEPS.subList(at, STEPS.size()).indexOf(line);
                        assertTrue(now >= at, "after step " + at + ": " + line + ", seed " + seed);
                        at = now;
                        seen.add(line);
                    }
                } while (!writer.isDone());
                writer.join();
                most = Math.max(most, seen.size());
                assertEquals(Collections.nCopies(100, STEPS.get(STEPS.size() - 1)), start(reader, null, journals(files)).lines());
            }
        });
    }

    private static long open(Path[] files) throws SQLException {
        long all = 0;
        for (Path file : files) try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            all += number(sql, "SELECT count(*) FROM prepared");
        }
        return all;
    }

    @Test
    void aProgramWithoutItsJournalDoesNotStart() throws Exception {
        Path program = program("answers.atto", Map.of()), letter = fresh(".txt");
        refusedStart(start(program, null), "start it with --journal PATH");
        Files.writeString(letter, "This is a letter and not a journal. ".repeat(100));
        refusedStart(start(program, null, "--journal", letter.toString()), "cannot open the journal");
        assertEquals(3600, Files.size(letter));
        refusedStart(start(program, null, "--journal", folder.toString()), "cannot open the journal");
    }

    private static void refusedStart(Result result, String reason) {
        assertEquals(List.of(), result.lines());
        assertEquals(1, result.code(), result.errors());
        assertTrue(result.errors().contains(reason), result.errors());
    }

    private static void refused(String file, Map<String, String> change, String reason) throws Exception {
        Path program = program(file, change);
        String message = String.valueOf(assertThrows(Exception.class, () -> LinkedProgramRunner.validate(program)).getMessage());
        assertTrue(message.contains(reason), message);
    }

    @Test
    void whatTheCompilerRefuses() throws Exception {
        String bank = resource("programs/bank_account.atto");
        refused("answers.atto", Map.of("bank_account.atto", bank.replace("balance + amount", "nothing + amount")), "bank_account.atto': unknown");
        refused("answers.atto", Map.of("bank_account.atto", bank.replace("pub durable", "durable")), "BankAccount");
        refused("answers.atto", Map.of("bank_account.atto", bank.replace("pub enum", "enum")), "AccountCommand");
        refused("answers.atto", Map.of("bank_account.atto", resource("publishing_account.atto")), "E_EVENT_SOURCED_CALL");
        // The state of a public actor is private unless the file says something else.
        refused("looks.atto", Map.of("bank_account.atto", bank.replace("define pub record", "define record")), "Account");
        // An actor cannot start a transaction while it decides or applies an event.
        for (String[] each : new String[][] {
                {"use namespace demo.bank;", "use namespace demo.bank;\nimport transaction from std.distributed.transaction;"},
                {"if (account.closed) {", "const other = BankAccount.ref_for(\"bob\");\n    if (account.closed) {"},
                {"if (account.closed) {", "await transaction.submit(\"x\", 1);\n    if (account.closed) {"},
                {"return match event over", "const sent = transaction.commit(\"x\", 1);\n    return match event over"}}) {
            assertTrue(bank.contains(each[0]));
            refused("answers.atto", Map.of("bank_account.atto", bank.replace(each[0], each[1])), "bank_account.atto': ");
        }
    }
}
