package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Effect;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedTestKit.Body;
import dev.oreslang.runtime.persistence.EventSourcedTestKit.Counting;
import dev.oreslang.runtime.persistence.EventSourcedTestKit.Failing;
import dev.oreslang.runtime.persistence.EventSourcedTransactionV1.Command;
import dev.oreslang.runtime.persistence.EventSourcedTransactionV1.Result;
import java.io.BufferedReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static dev.oreslang.runtime.persistence.EventSourcedTestKit.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * One command for each of several actors, in one commit. The rows in
 * transaction-vectors-v1.json come from the journal of atto-eventlog.rs.
 */
@Timeout(120)
final class EventSourcedTransactionV1Test {
    private static EventSourcedProgramV1 bank, publishing;
    @TempDir static Path guests;
    @TempDir Path folder;

    @BeforeAll
    static void prepare() throws Exception {
        EventSourcedActorSourceV1.compile(resource("bank_account.atto"), guests);
        bank = EventSourcedActorSourceV1.load(guests);
        publishing = compile(guests, resource("publishing_account.atto"));
        copySqlite(guests);
    }

    private Path database() { return folder.toAbsolutePath().resolve("bank.sqlite"); }
    private static Object open(String owner) { return bank.commandType().value("Open", Map.of("owner", owner)); }
    private static Object deposit(long amount) { return bank.commandType().value("Deposit", Map.of("amount", amount)); }
    private static Object withdraw(long amount) { return bank.commandType().value("Withdraw", Map.of("amount", amount)); }

    private static Result commit(String operation, Object... actorsAndCommands) throws Exception {
        List<Command> commands = new ArrayList<>();
        for (int i = 0; i < actorsAndCommands.length; i += 2)
            commands.add(new Command((EventSourcedActorV1) actorsAndCommands[i], actorsAndCommands[i + 1]));
        return wait(EventSourcedTransactionV1.commit(operation, commands));
    }
    private static Result wait(CompletionStage<Result> result) throws Exception { return result.toCompletableFuture().get(30, TimeUnit.SECONDS); }
    /** A result without replies. */
    private static Result not(Status status, int part, String detail) { return new Result(status, part, detail, List.of(), List.of()); }
    private static Result twice(long one, long other) { return new Result(Status.COMMITTED, -1, "", List.of(again(one), again(other)), List.of()); }
    private static Result refused(List<Integer> refusals, Reply... replies) {
        return new Result(Status.REFUSED, refusals.get(0), replies[refusals.get(0)].detail(), List.of(replies), refusals);
    }
    private static List<Long> versions(Result result) { return result.replies().stream().map(Reply::version).toList(); }
    private static Object balance(Reply reply) { return bank.stateType().field(reply.state(), "balance"); }
    private static List<Object> balances(Result result) {
        assertEquals(Status.COMMITTED, result.status(), result.toString());
        return result.replies().stream().map(EventSourcedTransactionV1Test::balance).toList();
    }

    private interface Accounts { void run(EventSourcedActorV1 ada, EventSourcedActorV1 bob) throws Exception; }
    private void accounts(ActorRuntime runtime, EventSourcedJournalV2 journal, Accounts body) throws Exception {
        try (var ada = EventSourcedActorV1.open(runtime, journal, "ada", bank); var bob = EventSourcedActorV1.open(runtime, journal, "bob", bank)) {
            body.run(ada, bob);
        }
    }
    private void accounts(Accounts body) throws Exception { withJournal(database(), (runtime, journal) -> accounts(runtime, journal, body)); }

    /** Ada has 100 and Bob has 10, both at version 3. */
    private static void fund(EventSourcedActorV1 ada, EventSourcedActorV1 bob) throws Exception {
        get(ada.submit("open", open("Ada")));
        get(bob.submit("open", open("Bob")));
        assertEquals(100L, balance(get(ada.submit("first", deposit(100)))));
        assertEquals(10L, balance(get(bob.submit("first", deposit(10)))));
    }

    @Test
    void severalProgramsCanOpenANewFileAtTheSameMoment() throws Exception {
        try (ExecutorService programs = Executors.newFixedThreadPool(8)) {
            for (int round = 0; round < 10; round++) {
                Path file = folder.toAbsolutePath().resolve("new-" + round);
                List<Callable<Void>> all = Collections.nCopies(8, () -> { new EventSourcedJournalV2(file, "tenant-a").close(); return null; });
                for (Future<Void> one : programs.invokeAll(all)) one.get();
            }
        }
    }

    @Test
    void allActorsChangeAndARepeatChangesNothing() throws Exception {
        accounts((ada, bob) -> {
            fund(ada, bob);
            Result done = commit("t", ada, withdraw(5), bob, deposit(5));
            assertEquals(List.of(95L, 15L), balances(done));
            assertEquals(List.of(4L, 4L), versions(done));
            assertEquals(twice(4, 4), commit("t", ada, withdraw(5), bob, deposit(5)));
        });
        Object before = rows(database()).get("events");
        accounts((ada, bob) -> {
            assertEquals(List.of(95L, 15L), List.of(balance(get(ada.ready())), balance(get(bob.ready()))));
            assertEquals(twice(4, 4), commit("t", bob, deposit(5), ada, withdraw(5)), "from the next owner, in another order");
            // The ID belongs to these commands of these actors.
            Result conflict = not(Status.CONFLICT, 0, "OPERATION_CONFLICT");
            assertEquals(conflict, commit("t", ada, withdraw(6), bob, deposit(6)));
            assertEquals(conflict, commit("t", ada, withdraw(5)));
            assertEquals(conflict, commit("t", ada, deposit(5), bob, withdraw(5)));
            assertEquals(Status.CONFLICT, get(ada.submit("t", withdraw(5))).status(), "also alone");
            assertEquals(conflict, commit("first", bob, withdraw(1), ada, deposit(1)));
            assertEquals(before, rows(database()).get("events"));
            assertEquals(List.of(0L, 110L), balances(commit("t2", bob, withdraw(15), ada, deposit(15))), "the owner goes on");
        });
    }

    @Test
    void ifOneActorSaysNoNoneChangesAndTheAnswerIsFinal() throws Exception {
        String poor = "insufficient funds", positive = "the amount must be positive";
        accounts((ada, bob) -> {
            fund(ada, bob);
            Object before = rows(database()).get("events");
            assertEquals(refused(List.of(1), EventSourcedTestKit.refused(3, false, ""), EventSourcedTestKit.refused(3, false, poor)),
                commit("t", ada, deposit(50), bob, withdraw(50)));
            for (boolean again : new boolean[] {false, true})
                assertEquals(refused(List.of(0, 1), EventSourcedTestKit.refused(3, again, positive), EventSourcedTestKit.refused(3, again, poor)),
                    commit("u", ada, withdraw(0), bob, withdraw(50)), "a repeat at once is a repeat");
            assertEquals(before, rows(database()).get("events"));
            get(bob.submit("more", deposit(1000)));
        });
        accounts((ada, bob) -> {
            assertEquals(refused(List.of(1), EventSourcedTestKit.refused(3, true, ""), EventSourcedTestKit.refused(3, true, poor)),
                commit("t", ada, deposit(50), bob, withdraw(50)), "also when there is enough money");
            assertEquals(List.of(150L, 960L), balances(commit("v", ada, deposit(50), bob, withdraw(50))));
        });
    }

    @Test
    void aFaultStoresNothingAndTheIdCanBeUsedAgain() throws Exception {
        accounts((ada, bob) -> {
            fund(ada, bob);
            commit("t", ada, withdraw(5), bob, deposit(5));
            get(bob.submit("max", deposit(Long.MAX_VALUE - 15)));
            Object before = rows(database());
            assertEquals(not(Status.FAULT, 1, "ArithmeticOverflowError"), commit("f", ada, withdraw(1), bob, deposit(1)));
            assertEquals(not(Status.FAULT, 1, "ArithmeticOverflowError"), commit("f", ada, withdraw(1000), bob, deposit(1)));
            assertEquals(not(Status.FAULT, 0, "INVALID_COMMAND: WRONG_TYPE"), commit("f", bob, 1L, ada, withdraw(1)));
            assertEquals(not(Status.FAULT, 0, "INVALID_COMMAND: INVALID_NAME"), commit(" ", bob, deposit(1), ada, withdraw(1)));
            assertEquals(not(Status.FAULT, 1, "SAME_ACTOR_TWICE"), commit("f", ada, withdraw(1), ada, deposit(1)));
            assertEquals(not(Status.FAULT, -1, "INVALID_TRANSACTION"), commit("f"));
            assertEquals(twice(4, 4), commit("t", ada, withdraw(5), bob, deposit(5)), "it would overflow now, but it is stored already");
            assertEquals(before, rows(database()));
            assertEquals(96L, balances(commit("f", bob, withdraw(1), ada, deposit(1))).get(1));
            withJournal(folder.toAbsolutePath().resolve("other.sqlite"), (runtime, journal) -> {
                try (var elsewhere = EventSourcedActorV1.open(runtime, journal, "eve", bank)) {
                    assertEquals(not(Status.FAULT, 1, "DIFFERENT_STORES"), commit("g", ada, withdraw(1), elsewhere, deposit(1)));
                }
            });
        });
    }

    @Test
    void anActorWithANewOwnerStopsTheTransactionButNotTheOtherActors() throws Exception {
        withJournal(database(), (runtime, journal) -> accounts(runtime, journal, (ada, bob) -> {
            fund(ada, bob);
            try (var next = EventSourcedActorV1.open(runtime, journal, "bob", bank)) {
                get(next.ready());
                assertEquals(not(Status.STALE, 1, "STALE_EPOCH"), commit("t", ada, withdraw(5), bob, deposit(5)));
                assertEquals(99L, balance(get(ada.submit("x", withdraw(1)))), "Ada goes on");
                assertEquals(not(Status.UNAVAILABLE, 1, "CLOSED"), commit("t", ada, withdraw(5), bob, deposit(5)));
                assertEquals(11L, balance(get(next.submit("y", deposit(1)))));
                assertEquals(List.of(94L, 16L), balances(commit("t", ada, withdraw(5), next, deposit(5))));
            }
        }));
    }

    @Test
    void aCommitWithAnUnknownOutcomeIsSettledBeforeTheAnswer() throws Exception {
        try (Failing journal = new Failing(database()); ActorRuntime runtime = new ActorRuntime()) {
            accounts(runtime, journal, (ada, bob) -> {
                fund(ada, bob);
                for (int i = 0; i < 4; i++) {
                    if (i % 2 == 0) journal.lose = 1 + i / 2; else journal.hide = 1 + i / 2;
                    assertEquals(List.of(99L - i, 11L + i), balances(commit("t-" + i, ada, withdraw(1), bob, deposit(1))));
                    journal.lose = 1;
                    assertEquals(twice(4 + i, 4 + i), commit("t-" + i, ada, withdraw(1), bob, deposit(1)), "a retry is a retry, also if its own commit fails first");
                }
            });
            for (boolean hidden : new boolean[] {false, true}) {
                accounts(runtime, journal, (ada, bob) -> {
                    get(ada.ready());
                    get(bob.ready());
                    if (hidden) journal.hide = 3; else journal.lose = 3;
                    assertEquals(not(Status.OUTCOME_UNKNOWN, -1, "COMMIT_FAILED"), commit("x-" + hidden, ada, withdraw(1), bob, deposit(1)));
                    for (var one : List.of(ada, bob)) assertEquals(Status.UNAVAILABLE, get(one.submit("next", deposit(1))).status(), "both have stopped");
                });
                accounts(runtime, journal, (ada, bob) -> {
                    Result settled = commit("x-" + hidden, ada, withdraw(1), bob, deposit(1));
                    assertEquals(Status.COMMITTED, settled.status());
                    for (Reply reply : settled.replies()) assertEquals(hidden, reply.duplicate());
                });
            }
            accounts(runtime, journal, (ada, bob) -> assertEquals(List.of(93L, 17L), balances(commit("last", ada, withdraw(1), bob, deposit(1)))));
        }
    }

    /** As the commands of a program. The transfer waits for the first command of Ada, and the last command of Bob comes after it. */
    @Test
    void noLaterCommandOvertakesATransaction() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(); var calls = new EventSourcedCallsV1(List.of(database()), List.of(bank))) {
            List<CompletableFuture<String>> answers = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 50; i++) for (String[] each : new String[][] {
                    {"submit", "open", "ada " + i, "1", "Ada"}, {"submit", "open", "bob " + i, "1", "Bob"}, {"submit", "first", "bob " + i, "2", "10"},
                    {"submit", "money", "ada " + i, "2", "5"}, {"commit", "transfer", "ada " + i, "2", "10", "bob " + i, "3", "10"}, {"submit", "late", "bob " + i, "3", "10"}}) {
                StringBuilder request = new StringBuilder(EventSourcedCallsV1.item(each[0]) + EventSourcedCallsV1.item(each[1]));
                for (int at = 2; at < each.length; at += 3)
                    request.append(EventSourcedCallsV1.item(String.join("", java.util.stream.Stream.of("demo.bank", "BankAccount.account", each[at], each[at + 1], each[at + 2]).map(EventSourcedCallsV1::item).toList())));
                answers.add(calls.call(runtime, request.toString()).toCompletableFuture());
                expected.add(each[1].equals("late") ? "7:refused0:1:018:insufficient funds" : "9:committed0:");
            }
            assertEquals(expected, answers.stream().map(CompletableFuture::join).toList());
        }
    }

    /** Transactions in both directions and single commands at once. With one thread, a wait for each other would show. */
    @Test
    void transactionsThatWantTheSameActorsDoNotWaitForEachOther() throws Exception {
        withJournal(database(), (runtime, journal) -> {
            List<EventSourcedActorV1> all = new ArrayList<>();
            for (int i = 0; i < 6; i++) all.add(EventSourcedActorV1.open(runtime, journal, "count-" + i, new Counting(1)));
            Random random = new Random(7);
            List<CompletionStage<Result>> transactions = new ArrayList<>();
            List<CompletionStage<Reply>> alone = new ArrayList<>();
            long[] expected = new long[all.size()];
            for (int n = 0; n < 300; n++) {
                List<Integer> chosen = new ArrayList<>(IntStream.range(0, all.size()).boxed().toList());
                Collections.shuffle(chosen, random);
                List<Command> commands = new ArrayList<>();
                for (int i : chosen.subList(0, 2 + n % 4)) { commands.add(new Command(all.get(i), 1L)); expected[i]++; }
                transactions.add(EventSourcedTransactionV1.commit("t-" + n, commands));
                alone.add(all.get(n % 6).submit("s-" + n, 1L));
                expected[n % 6]++;
            }
            for (var one : transactions) assertEquals(Status.COMMITTED, wait(one).status());
            for (var one : alone) assertEquals(Status.COMMITTED, get(one).status());
            for (int i = 0; i < all.size(); i++) assertEquals(expected[i] + 1, get(all.get(i).submit("end", 1L)).state());
            all.forEach(EventSourcedActorV1::close);
        });
    }

    @Test
    void actorsThatHaveClosedOrAreFullAreReported() throws Exception {
        withJournal(database(), (runtime, journal) -> accounts(runtime, journal, (ada, bob) -> {
            fund(ada, bob);
            bob.close();
            assertEquals(not(Status.UNAVAILABLE, 1, "CLOSED"), commit("t", ada, withdraw(1), bob, deposit(1)));
            assertEquals(99L, balance(get(ada.submit("t", withdraw(1)))), "nothing was stored, and Ada goes on");
        }));
    }

    @Test
    void actorsOfDifferentTypesAndEffects() throws Exception {
        List<Effect> sent = new CopyOnWriteArrayList<>();
        Map<String, Long> money = Map.of("amount", 30L);
        Object out = publishing.commandType().value("Withdraw", money);
        withJournal(database(), (runtime, journal) -> {
            try (var ada = EventSourcedActorV1.open(runtime, journal, "ada", publishing, sent::add);
                 var count = EventSourcedActorV1.open(runtime, journal, "transfers", new Counting(1))) {
                get(ada.submit("in", publishing.commandType().value("Deposit", Map.of("amount", 100L))));
                Result done = commit("t", count, 7L, ada, out);
                assertEquals(List.of(Status.COMMITTED, 7L), List.of(done.status(), done.replies().get(0).state()));
                assertEquals(Status.COMMITTED, commit("t", ada, out, count, 7L).status());
                // The actor replies and then sends, so only the next answer comes after that.
                assertEquals(List.of("t"), sent.stream().map(Effect::operation).toList(), "a retry sends nothing");
                Result no = commit("u", ada, publishing.commandType().value("Withdraw", Map.of("amount", 1000L)), count, 1L);
                assertEquals(List.of(Status.REFUSED, 0), List.of(no.status(), no.part()));
                assertEquals(1, sent.size(), "a refused transaction sends nothing");
            }
            sent.clear();
            try (var ada = EventSourcedActorV1.open(runtime, journal, "ada", publishing, sent::add)) {
                get(ada.ready());
                assertEquals(List.of("t"), sent.stream().map(Effect::operation).toList());
            }
        });
    }

    @Test
    void limitsHoldForTheWholeCommit() throws Exception {
        Body body = (runtime, journal) -> {
            List<EventSourcedActorV1> all = new ArrayList<>();
            for (int i = 0; i < 65; i++) all.add(EventSourcedActorV1.open(runtime, journal, "c-" + i, new Counting(1)));
            List<Command> each = new ArrayList<>();
            for (var one : all) each.add(new Command(one, 1L));
            assertEquals(not(Status.FAULT, -1, "INVALID_TRANSACTION"), wait(EventSourcedTransactionV1.commit("a", each)));
            assertEquals(Status.COMMITTED, wait(EventSourcedTransactionV1.commit("a", each.subList(0, 64))).status());
            assertEquals(not(Status.FAULT, -1, "TOO_LARGE"), commit("b", all.get(0), -200L, all.get(1), -200L));
            List<Command> many = new ArrayList<>(each.subList(0, 50));
            many.set(0, new Command(all.get(0), -200L));
            Result done = wait(EventSourcedTransactionV1.commit("b", many));
            assertEquals(List.of(Status.COMMITTED, 201L, 2L), List.of(done.status(), done.replies().get(0).state(), done.replies().get(1).state()), "the owner goes on");
            all.forEach(EventSourcedActorV1::close);
        };
        withJournal(database(), body);
        List<Map<String, Object>> saved = list(rows(database()).get("snapshots"));
        assertEquals(List.of("202"), saved.stream().map(row -> row.get("sequence")).toList(), "the commit saved the state of the actor with many new events");
    }

    @Test
    void aLostHalfIsNoticed() throws Exception {
        accounts((ada, bob) -> {
            fund(ada, bob);
            commit("t", ada, withdraw(5), bob, deposit(5));
            sql(database(), "DROP TRIGGER operations_no_delete",
                "DELETE FROM operations WHERE operation='t' AND rowid=(SELECT max(rowid) FROM operations)");
            assertEquals(not(Status.UNAVAILABLE, 1, "CORRUPT_JOURNAL"), commit("t", ada, withdraw(5), bob, deposit(5)));
        });
    }

    /** Reads the command of the shared vectors, which are its exact bytes. */
    private static Object command(String hex) {
        ByteBuffer bytes = ByteBuffer.wrap(HexFormat.of().parseHex(hex));
        int kind = bytes.getInt();
        if (kind != 1) return kind == 2 ? deposit(bytes.getLong()) : withdraw(bytes.getLong());
        byte[] name = new byte[bytes.getInt()];
        bytes.get(name);
        return open(new String(name, StandardCharsets.UTF_8));
    }

    @Test
    void theFileHasTheRowsOfTheRustJournal() throws Exception {
        Map<String, Object> shared = vectors("transaction-vectors-v1.json");
        withJournal(database(), (runtime, journal) -> {
            List<EventSourcedActorV1> actors = new ArrayList<>();
            for (Map<String, Object> step : list(shared.get("steps"))) {
                if (step.get("take") instanceof List<?> keys) {
                    actors.forEach(EventSourcedActorV1::close);
                    actors.clear();
                    for (Object key : keys) actors.add(EventSourcedActorV1.open(runtime, journal, (String) key, bank));
                    continue;
                }
                List<Command> commands = new ArrayList<>();
                for (Object one : (List<?>) step.get("commands")) {
                    List<?> pair = (List<?>) one;
                    commands.add(new Command(actors.get(Integer.parseInt((String) pair.get(0))), command((String) pair.get(1))));
                }
                String operation = (String) step.get("operation");
                Status status = step.containsKey("alone") ? get(commands.get(0).actor().submit(operation, commands.get(0).command())).status()
                    : wait(EventSourcedTransactionV1.commit(operation, commands)).status();
                assertEquals(step.get("status"), status.name(), operation);
            }
            actors.forEach(EventSourcedActorV1::close);
        });
        Map<String, Object> stored = new HashMap<>(rows(database()));
        stored.remove("snapshots");
        assertEquals(shared.get("rows"), stored);
    }

    /** A process with both accounts, and what it has said. */
    private final class Transfers implements AutoCloseable {
        final Process process;
        final BufferedReader output;
        final List<String> balances;
        Transfers(int next, String when) throws Exception {
            process = java(guests, DurableTransferMain.class, database().toString(), guests.toString(), "" + next, when)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            output = process.inputReader();
            String ready = output.readLine();
            assertTrue(ready != null && ready.startsWith("READY "), "the program said " + ready);
            balances = List.of(ready.substring(6).split(" "));
        }
        @Override public void close() throws Exception { process.destroyForcibly().waitFor(); }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aCrashBeforeTheCommitLosesAllOfItAndACrashAfterItLosesNothing() throws Exception {
        accounts(EventSourcedTransactionV1Test::fund);
        String[][] cases = {{"before", "100", "10"}, {"after", "100", "10"}, {"run", "99", "11"}};
        for (String[] one : cases) try (Transfers program = new Transfers(1, one[0])) {
            assertEquals(List.of(one[1], one[2]), program.balances, one[0]);
            assertEquals(one[0].equals("run") ? "COMMITTED 1" : null, program.output.readLine());
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void killsAtRandomMomentsNeverLeaveHalfATransferAndNoReaderSeesOne() throws Exception {
        accounts((ada, bob) -> {
            fund(ada, bob);
            get(ada.submit("more", deposit(1_000_000)));
        });
        long seed = Long.getLong("durable.crash.seed", System.nanoTime());
        int kills = Integer.getInteger("durable.crash.kills", 3), acknowledged = 0;
        Random random = new Random(seed);
        boolean[] over = {false};
        CompletableFuture<Integer> reads = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database());
                 var half = db.prepareStatement("SELECT operation FROM operations WHERE operation LIKE 't-%' GROUP BY operation HAVING count(*)<>2")) {
                for (int count = 1;; count++) {
                    try (var found = half.executeQuery()) { assertFalse(found.next(), "a reader saw half a transfer"); }
                    synchronized (over) { if (over[0]) { reads.complete(count); return; } }
                }
            } catch (Throwable error) { reads.completeExceptionally(error); }
        });
        reader.start();
        try {
            for (int kill = 0; kill <= kills; kill++) try (Transfers program = new Transfers(acknowledged + 1, "run")) {
                long ada = Long.parseLong(program.balances.get(0)), bob = Long.parseLong(program.balances.get(1));
                assertEquals(1_000_110, ada + bob, "seed " + seed);
                assertTrue(bob - 10 == acknowledged || bob - 10 == acknowledged + 1, (bob - 10) + " after " + acknowledged + ", seed " + seed);
                if (kill == kills) break;
                CompletableFuture.runAsync(program.process.toHandle()::destroyForcibly, // The process itself would also close its output.
                    CompletableFuture.delayedExecutor(100_000 + random.nextInt(400_000), TimeUnit.MICROSECONDS));
                for (String line; (line = program.output.readLine()) != null;) assertEquals("COMMITTED " + ++acknowledged, line);
            }
        } finally { synchronized (over) { over[0] = true; } }
        assertTrue(reads.get(30, TimeUnit.SECONDS) > kills);
        assertTrue(acknowledged > kills, "transfers must be stored between the kills");
        System.out.println("transfers=" + acknowledged + " kills=" + kills + " reads=" + reads.get() + " seed=" + seed);
    }
}
