package dev.oreslang.runtime.persistence;

import static dev.oreslang.runtime.persistence.EventSourcedCallsV1.item;
import static dev.oreslang.runtime.persistence.EventSourcedTestKit.compile;
import static dev.oreslang.runtime.persistence.EventSourcedTestKit.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.ActorRuntime;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Requests for the states of several actors, as text. The cases are those of "reading actors"
 * in atto-source.llvm (tests/event_sourced_calls_v1.test.mjs).
 */
@Timeout(120)
final class EventSourcedReadV1Test {
    @TempDir static Path folder;
    private static final List<EventSourcedProgramV1> PROGRAMS = new ArrayList<>();
    private static int files;

    @BeforeAll
    static void prepare() throws Exception {
        PROGRAMS.add(compile(folder, resource("bank_account.atto")));
        PROGRAMS.add(compile(folder, """
            use namespace demo.mixed;
            define record All as bool b; int a; string t; end
            define durable actor Mixed implements EventSourced<All, int, int> as
              state { let All seen = { b: false, a: 0, t: "" }; }
              pure decide(All seen, int change): Result<Array<int>, string> { return Ok([change]); }
              pure apply_event(All seen, int event): All { return { b: true, a: event, t: "3:é\\n" }; }
            end
            """));
        PROGRAMS.add(compile(folder, """
            use namespace demo.door;
            define enum Door { Shut, Open { by: string, times: int } }
            define durable actor Gate implements EventSourced<Door, int, int> as
              state { let Door door = Door.Shut; }
              pure decide(Door door, int change): Result<Array<int>, string> { return Ok([change]); }
              pure apply_event(Door door, int event): Door { return Door.Open({ by: "é:", times: event }); }
            end
            """));
        PROGRAMS.add(new EventSourcedTestKit.Counting(1));
    }

    private static synchronized List<Path> files(int count) {
        return IntStream.range(0, count).mapToObj(i -> folder.toAbsolutePath().resolve("read-" + ++files + ".db")).toList();
    }

    private static String list(Object... texts) {
        StringBuilder out = new StringBuilder();
        for (Object text : texts) out.append(item("" + text));
        return out.toString();
    }
    private static String named(String key) { return list("demo.bank", "BankAccount.account", key); }
    private static String deposit(String key, long amount) { return named(key) + list(2, amount); }
    private static String person(long balance, String owner) { return list(balance, "false", owner); } // In stored order.
    private static String states(String... all) { return list("read", "") + list((Object[]) all); }
    private static String read(String... actors) { return list("read") + list((Object[]) actors); }
    private static String commit(String operation, String... commands) { return list("commit", operation) + list((Object[]) commands); }
    private static final String DONE = list("committed", "");

    private static final class Program implements AutoCloseable {
        final ActorRuntime runtime = new ActorRuntime();
        final EventSourcedCallsV1 calls;
        Program(List<Path> files) { calls = new EventSourcedCallsV1(files, PROGRAMS); }
        CompletableFuture<String> begin(String request) { return calls.call(runtime, request).toCompletableFuture(); }
        String call(String request) throws Exception { return begin(request).get(30, TimeUnit.SECONDS); }
        @Override public void close() { calls.close(); runtime.close(); }
    }

    @Test
    void everyKindOfStateInTheOrderOfTheQuestions() throws Exception {
        String mixed = list("demo.mixed", "Mixed.seen", "x"), gate = list("demo.door", "Gate.door", "x"), total = list("demo.count", "Counting.total", "x");
        for (int journals : new int[] {1, 3}) try (Program one = new Program(files(journals))) {
            assertEquals(states(person(0, ""), list(1), list(0), list(0, "false", "")), one.call(read(named("new"), gate, total, mixed)));
            assertEquals(DONE, one.call(commit("all", mixed + list(Long.MIN_VALUE), gate + list(9), total + list(7), named("ada") + list(1, "Zoë"))));
            String seen = list(Long.MIN_VALUE, "true", "3:é\n");
            assertEquals(states(seen, seen, list(2, "é:", 9), person(0, "Zoë"), list(7)), one.call(read(mixed, mixed, gate, named("ada"), total)));
        }
    }

    @Test
    void aWrongQuestion() throws Exception {
        List<Path> file = files(1);
        try (Program bank = new Program(file)) {
            for (String request : List.of(list("read", "ada"), list("read", ""), read(named("ada") + list(4)), read(named("ada"), "x")))
                assertEquals(list("fault", "INVALID_REQUEST"), bank.call(request));
            assertEquals(list("fault", "UNKNOWN_ACTOR_TYPE"), bank.call(read(list("demo.bank", "Other.account", "a"))));
            assertTrue(bank.call(read(named(""))).startsWith("5:fault"));
            assertEquals(list("fault", "INVALID_READ"), bank.call(read()));
            String[] many = IntStream.range(0, 65).mapToObj(i -> named("k" + i)).toArray(String[]::new);
            assertEquals(list("fault", "INVALID_READ"), bank.call(read(many)));
            assertEquals(states(Stream.generate(() -> person(0, "")).limit(64).toArray(String[]::new)), bank.call(read(Arrays.copyOf(many, 64))));
        }
        // The two are the number of the journal.
        assertEquals(List.of("no transaction", "place"), EventSourcedTestKit.list(EventSourcedTestKit.rows(file.get(0)).get("operations")).stream().map(row -> row.get("operation")).sorted().toList());
    }

    /** The first program still has an old state of these actors in its memory. */
    @Test
    void itNeverGivesAStateThatAnotherProgramHasChanged() throws Exception {
        String[] keys = {"ada", "bob", "cy", "dan"};
        for (int journals : new int[] {1, 3}) {
            List<Path> files = files(journals);
            try (Program one = new Program(files); Program two = new Program(files)) {
                long[] balances = new long[4];
                for (int i = 0; i < 24; i++) {
                    int from = i % 4, to = (i + 1 + i % 3) % 4;
                    balances[from] += 5;
                    balances[to] += 7;
                    assertEquals(DONE, two.call(commit("t" + i, deposit(keys[from], 5), deposit(keys[to], 7))));
                    // Sometimes all of them, and sometimes only one. Then the others are still open in `one`.
                    int[] some = i % 2 == 0 ? new int[] {from} : new int[] {0, 1, 2, 3};
                    assertEquals(states(Arrays.stream(some).mapToObj(at -> person(balances[at], "")).toArray(String[]::new)),
                        one.call(read(Arrays.stream(some).mapToObj(at -> named(keys[at])).toArray(String[]::new))));
                }
            }
        }
    }

    @Test
    void questionsAndCommandsAreDoneInTheirOrder() throws Exception {
        for (int journals : new int[] {1, 3}) try (Program bank = new Program(files(journals))) {
            List<CompletableFuture<String>> answers = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                // In both orders, so that two of them would wait for each other for ever.
                answers.add(bank.begin(i % 2 == 0 ? read(named("ada"), named("bob")) : read(named("bob"), named("ada"), named("bob"))));
                expected.add(i % 2 == 0 ? states(person(i, ""), person(i, "")) : states(person(i, ""), person(i, ""), person(i, "")));
                answers.add(bank.begin(commit("t" + i, deposit("bob", 1), deposit("ada", 1))));
                expected.add(DONE);
            }
            List<String> got = new ArrayList<>();
            for (var answer : answers) got.add(answer.get(60, TimeUnit.SECONDS));
            assertEquals(expected, got);
        }
    }
}
