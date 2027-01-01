package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guest-source tests for the shared std/future module
 * (atto-spec#905/#907, atto-platform-conformance#2328 A02-A05, A08, A17-A18):
 *
 * <ul>
 *   <li>{@code future.all_settled} / {@code future.any} OBSERVE already
 *       started Futures and never cancel them.</li>
 *   <li>{@code future.map_limit} / {@code future.parallel_limit} OWN lazy
 *       work: at most {@code limit} children are active, results keep input
 *       order, the first failure stops admission and cancels siblings, and
 *       {@code await} returns only after every admitted child retired.</li>
 * </ul>
 */
@Timeout(20)
final class StdAsyncCompositionTest {
    private static final String LOG = """
            fnc note(Channel<int> log, int change): void { val kept = try writech log, change; return; }
            fnc report(Channel<int> log): string {
              let mut int now = 0;
              let mut int peak = 0;
              let mut int started = 0;
              while (true) {
                val Option<int> change = try readch log;
                if change.is_none(); do break; fi
                val int step = change.unwrap();
                set now <- now + step;
                if step == 1; do set started <- started + 1; fi
                if now > peak; do set peak <- now; fi
              }
              return "|peak=" + peak.to_string() + "|started=" + started.to_string();
            }
            """;

    @Test
    void allSettledReportsEveryInputInInputOrder() throws Exception {
        assertEquals("[Ok(1), Err(Error{message=boom}), Err(#cancelled)]", run("""
                fnc ok(int x): Future<int> { return task { rt cooperate; return x; }; }
                fnc bad(int x): Future<int> { return task { rt cooperate; throw! Error("boom"); }; }
                pub async fnc main(): void {
                  let Future<int> spin = task { loop { rt cooperate; } return 0; };
                  spin.cancel();
                  stdio.stdout.write(await future.all_settled([ok(1), bad(2), spin]));
                }
                """));
    }

    @Test
    void allSettledOfNothingIsEmpty() throws Exception {
        assertEquals("[]", run("""
                pub async fnc main(): void {
                  stdio.stdout.write(await future.all_settled<int>([]));
                }
                """));
    }

    @Test
    void allSettledNeverConvertsAPanicIntoAValue() {
        RuntimeException panic = assertThrows(RuntimeException.class, () -> run("""
                fnc ok(int x): Future<int> { return task { rt cooperate; return x; }; }
                fnc bad(int x): Future<int> { return task { rt cooperate; panic! Error("kaboom"); }; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.all_settled([ok(1), bad(2)]));
                }
                """));
        assertTrue(panic.getMessage().contains("kaboom"), panic.getMessage());
    }

    @Test
    void anyReturnsTheFirstSuccessAndSkipsOrdinaryFailures() throws Exception {
        assertEquals("7", run("""
                fnc ok(int x): Future<int> { return task { rt cooperate; rt cooperate; return x; }; }
                fnc bad(int x): Future<int> { return task { throw! Error("boom"); }; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.any([bad(1), ok(7)]));
                }
                """));
    }

    @Test
    void anyFailureWhenEverythingFailsIsAnOrdinarySettleableError() throws Exception {
        String out = run("""
                fnc bad(int x): Future<int> { return task { throw! Error("boom"); }; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.all_settled([future.any([bad(1), bad(2)])]));
                }
                """);
        assertTrue(out.startsWith("[Err("), out);
        assertTrue(out.contains("none of 2 inputs succeeded (2 failed, 0 cancelled)"), out);
    }

    @Test
    void anyRejectsAnEmptyList() {
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                pub async fnc main(): void {
                  stdio.stdout.write(await future.any<int>([]));
                }
                """));
        assertTrue(rejected.getMessage().contains("at least one"), rejected.getMessage());
    }

    @Test
    void mapLimitPreservesInputOrderAndNeverExceedsTheLimit() throws Exception {
        // Items finish out of order (spin length = x); output keeps input order.
        assertEquals("[50, 10, 40, 20, 30, 10]|peak=2|started=6", run(LOG + """
                susp fnc work(Channel<int> log, int x): int {
                  note(log, 1);
                  let mut int spins = 0;
                  while spins < x * 3 {
                    rt cooperate;
                    spins = spins + 1;
                  }
                  note(log, -1);
                  return x * 10;
                }
                pub async fnc main(): void {
                  val Channel<int> log = Channel.new<int>(64);
                  stdio.stdout.write(await future.map_limit([5, 1, 4, 2, 3, 1], 2,
                      susp |int x| : int -> work(log, x)));
                  stdio.stdout.write(report(log));
                }
                """));
    }

    @Test
    void mapLimitAcceptsAsyncFunctionsAndPlainLambdas() throws Exception {
        assertEquals("[2, 4, 6, 8]|[11, 12, 13]|[]", run("""
                fnc dbl(int x): Future<int> { return task { rt cooperate; return x * 2; }; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.map_limit([1, 2, 3, 4], 2, dbl));
                  stdio.stdout.write("|");
                  stdio.stdout.write(await future.map_limit([1, 2, 3], 8, |int x| -> x + 10));
                  stdio.stdout.write("|");
                  stdio.stdout.write(await future.map_limit([], 2, dbl));
                }
                """));
    }

    @Test
    void mapLimitRejectsANonPositiveLimit() {
        for (String limit : new String[] {"0", "-1"}) {
            RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                    fnc dbl(int x): Future<int> { return task { return x * 2; }; }
                    pub async fnc main(): void {
                      stdio.stdout.write(await future.map_limit([1], %s, dbl));
                    }
                    """.formatted(limit)));
            assertTrue(rejected.getMessage().contains("requires a limit of at least 1"),
                    rejected.getMessage());
        }
    }

    @Test
    void mapLimitFailFastStopsAdmissionAndRetiresSiblingsBeforeAwaitReturns() throws Exception {
        // Item 0 never finishes on its own; item 1 fails. Items 2..4 must
        // never start, and item 0's defer must run BEFORE await returns.
        assertEquals("cleanup|[Err(Error{message=bad item})]|peak=2|started=2", run(LOG + """
                susp fnc work(Channel<int> log, int x): int {
                  note(log, 1);
                  if x == 0; do
                    defer stdio.stdout.write("cleanup|");
                    loop { rt cooperate; }
                  fi
                  rt cooperate;
                  throw! Error("bad item");
                }
                pub async fnc main(): void {
                  val Channel<int> log = Channel.new<int>(64);
                  val settled = await future.all_settled(
                      [future.map_limit([0, 1, 2, 3, 4], 2, susp |int x| : int -> work(log, x))]);
                  stdio.stdout.write(settled);
                  stdio.stdout.write(report(log));
                }
                """));
    }

    @Test
    void cancellingTheParentTaskUnwindsEveryAdmittedChild() throws Exception {
        assertEquals("cc#cancelled|end", run("""
                fnc spin(int x): Future<int> {
                  let Future<int> t = task {
                    defer stdio.stdout.write("c");
                    loop { rt cooperate; }
                    return x;
                  };
                  return t;
                }
                pub async fnc main(): void {
                  let Future<void> parent = task {
                    val r = await future.map_limit([1, 2, 3], 2, spin);
                    stdio.stdout.write("never");
                    return;
                  };
                  let mut int i = 0;
                  while i < 20 {
                    rt cooperate;
                    i = i + 1;
                  }
                  parent.cancel();
                  stdio.stdout.write(await parent.get_done());
                  stdio.stdout.write("|end");
                }
                """));
    }

    @Test
    void parallelLimitRunsLazyStepsOneAtATime() throws Exception {
        assertEquals("ab[1, 2]", run("""
                fnc a(): int { stdio.stdout.write("a"); return 1; }
                fnc b(): int { stdio.stdout.write("b"); return 2; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.parallel_limit([a, b], 1));
                }
                """));
    }

    @Test
    void parallelLimitRejectsAlreadyStartedFutures() {
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                fnc one(): Future<int> { return task { return 1; }; }
                pub async fnc main(): void {
                  stdio.stdout.write(await future.parallel_limit([one()], 1));
                }
                """));
        assertTrue(rejected.getMessage().contains("needs a function here; got Named[name=Future"),
                rejected.getMessage());
    }

    /** atto-spec#935: a map_limit child owns the susp callee its worker call started. */
    @Test
    void cancellingTheParentUnwindsSuspWorkerCalleesBeforeGetDone() throws Exception {
        assertEquals("dd#cancelled|end", run("""
                susp fnc spin(int x): int {
                  defer stdio.stdout.write("d");
                  loop { rt cooperate; }
                  return x;
                }
                pub susp fnc main(): void {
                  let Future<void> parent = task {
                    val r = await future.map_limit([1, 2, 3], 2, spin);
                    stdio.stdout.write("never");
                    return;
                  };
                  let mut int i = 0;
                  while i < 20 {
                    rt cooperate;
                    i = i + 1;
                  }
                  parent.cancel();
                  stdio.stdout.write(await parent.get_done());
                  stdio.stdout.write("|end");
                }
                """));
    }

    @Test
    void cancellingATaskCancelsTheSuspendingCalleeItRuns() throws Exception {
        assertEquals("d#cancelled", run("""
                susp fnc spin(int x): int {
                  defer stdio.stdout.write("d");
                  loop { rt cooperate; }
                  return x;
                }
                pub async fnc main(): void {
                  let Future<void> parent = task {
                    val r = spin(1);
                    return;
                  };
                  let mut int i = 0;
                  while i < 20 {
                    rt cooperate;
                    i = i + 1;
                  }
                  parent.cancel();
                  stdio.stdout.write(await parent.get_done());
                }
                """));
    }

    /** Awaiting a stored Future (not a direct call) keeps its existing behaviour. */
    @Test
    void awaitingAStoredFutureIsUnchanged() throws Exception {
        assertEquals("7", run("""
                fnc slow(int x): Future<int> { return task { rt cooperate; return x; }; }
                pub async fnc main(): void {
                  val f = slow(7);
                  stdio.stdout.write(await f);
                }
                """));
    }

    /** Normal completion still returns the callee's value after it retires. */
    @Test
    void awaitedAsyncCalleeResultIsUnchanged() throws Exception {
        assertEquals("42", run("""
                fnc answer(int x): Future<int> { return task {
                  defer rt cooperate;
                  rt cooperate;
                  return x + 1;
                }; }
                pub async fnc main(): void {
                  let Future<int> t = task { return await answer(41); };
                  stdio.stdout.write(await t);
                }
                """));
    }

    /** A direct-style susp call is a value, not a Future: rejected before execution. */
    @Test
    void observingOperationsRejectNonFutureListsStatically() {
        for (String op : new String[] {"all_settled", "any"}) {
            RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                    susp fnc one(): int { return 1; }
                    pub susp fnc main(): void {
                      stdio.stdout.write(await future.%s([one()]));
                    }
                    """.formatted(op)));
            assertTrue(rejected.getMessage().contains("cannot infer generic parameter(s) [T] for function future." + op),
                    rejected.getMessage());
            assertFalse(rejected.getMessage().contains("delivered twice"), rejected.getMessage());
        }
    }

    @Test
    void parallelLimitRejectsAListOfValuesStatically() {
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                susp fnc one(): int { return 1; }
                pub susp fnc main(): void {
                  stdio.stdout.write(await future.parallel_limit([one()], 1));
                }
                """));
        assertTrue(rejected.getMessage().contains("needs a function here; got INT"),
                rejected.getMessage());
        assertFalse(rejected.getMessage().contains("delivered twice"), rejected.getMessage());
    }

    @Test
    void mapLimitRejectsANonIntLimitAndANonListInputStatically() {
        RuntimeException limit = assertThrows(RuntimeException.class, () -> run("""
                susp fnc dbl(int x): int { return x * 2; }
                pub susp fnc main(): void {
                  stdio.stdout.write(await future.map_limit([1], "2", dbl));
                }
                """));
        assertTrue(limit.getMessage().contains("expected INT in call to function future.map_limit"), limit.getMessage());
        RuntimeException items = assertThrows(RuntimeException.class, () -> run("""
                susp fnc dbl(int x): int { return x * 2; }
                pub susp fnc main(): void {
                  stdio.stdout.write(await future.map_limit(3, 2, dbl));
                }
                """));
        assertTrue(items.getMessage().contains("future.map_limit"), items.getMessage());
    }

    @Test
    void mapLimitAcceptsANamedSuspWorkerInItsSuspendingSlot() throws Exception {
        assertEquals("[2, 4, 6]", run("""
                susp fnc dbl(int x): int { rt cooperate; return x * 2; }
                pub susp fnc main(): void {
                  stdio.stdout.write(await future.map_limit([1, 2, 3], 2, dbl));
                }
                """));
    }

    /** Channel stage: out-of-order completion, in-order output, output closed at end of input. */
    @Test
    void channelStageWritesResultsInInputOrderAndClosesOutput() throws Exception {
        assertEquals("2 4 6 8 10 |count=5|closed=true", run("""
                susp fnc dbl(int x): int {
                  let mut int spins = 0;
                  while spins < (6 - x) * 2 {
                    rt cooperate;
                    spins = spins + 1;
                  }
                  return x * 2;
                }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(2);
                  val Channel<int> output = Channel.new<int>(1);
                  let Future<void> producer = task {
                    let mut int i = 1;
                    while i <= 5 {
                      writech input, i;
                      i = i + 1;
                    }
                    input.close();
                    return;
                  };
                  val Future<int> stage = future.map_limit(input, 2, dbl, output);
                  let mut int n = 0;
                  while n < 5 {
                    stdio.stdout.write(readch output);
                    stdio.stdout.write(" ");
                    n = n + 1;
                  }
                  await producer;
                  stdio.stdout.write("|count=");
                  stdio.stdout.write(await stage);
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(output.is_closed());
                }
                """));
    }

    /** Two stages a -> dbl -> b -> inc -> c. */
    @Test
    void chainedChannelStagesFormAPipeline() throws Exception {
        assertEquals("3 5 7 9 |4,4|closed=true", run("""
                susp fnc dbl(int x): int { rt cooperate; return x * 2; }
                susp fnc inc(int x): int { rt cooperate; return x + 1; }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(1);
                  val Channel<int> b = Channel.new<int>(1);
                  val Channel<int> c = Channel.new<int>(1);
                  let Future<void> producer = task {
                    let mut int i = 1;
                    while i <= 4 {
                      writech a, i;
                      i = i + 1;
                    }
                    a.close();
                    return;
                  };
                  val Future<int> first = future.map_limit(a, 3, dbl, b);
                  val Future<int> second = future.map_limit(b, 2, inc, c);
                  let mut int n = 0;
                  while n < 4 {
                    stdio.stdout.write(readch c);
                    stdio.stdout.write(" ");
                    n = n + 1;
                  }
                  await producer;
                  stdio.stdout.write("|");
                  stdio.stdout.write(await first);
                  stdio.stdout.write(",");
                  stdio.stdout.write(await second);
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(c.is_closed());
                }
                """));
    }

    /** First worker failure cancels the in-flight sibling, which retires before the stage fails. */
    @Test
    void channelStageFailFastRetiresInFlightWorkThenClosesOutput() throws Exception {
        assertEquals("cleanup|[Err(Error{message=bad item})]|closed=true", run("""
                susp fnc work(int x): int {
                  if x == 1; do
                    defer stdio.stdout.write("cleanup|");
                    loop { rt cooperate; }
                  fi
                  rt cooperate;
                  if x == 2; do throw! Error("bad item"); fi
                  return x;
                }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(8);
                  val Channel<int> output = Channel.new<int>(8);
                  let mut int i = 1;
                  while i <= 5 {
                    writech input, i;
                    i = i + 1;
                  }
                  input.close();
                  val Future<int> stage = future.map_limit(input, 2, work, output);
                  stdio.stdout.write(await future.all_settled([stage]));
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(output.is_closed());
                }
                """));
    }

    /** No consumer: limit (2) + output capacity (1) items are taken; the producer then stalls. */
    @Test
    void channelStageBackpressuresItsProducer() throws Exception {
        assertEquals("produced=3|123|stage=3", run("""
                // Nobody reads `output` (capacity 1). With limit 2 the stage may hold at most
                // 2 items in flight plus 1 buffered result: the rendezvous producer must stall
                // after 3 items instead of the stage buffering everything.
                define class Produced as
                  pub let int count = 0;
                end
                susp fnc id(int x): int { rt cooperate; return x; }
                pub susp fnc main(): void {
                  val produced = SharedMutex.new(new Produced());
                  val Channel<int> input = Channel.new<int>(0);
                  val Channel<int> output = Channel.new<int>(1);
                  let Future<void> producer = task {
                    let mut int i = 1;
                    while i <= 10 {
                      writech input, i;
                      block {
                        val g = produced.lock();
                        g.count = g.count + 1;
                      }
                      i = i + 1;
                    }
                    return;
                  };
                  val Future<int> stage = future.map_limit(input, 2, id, output);
                  let mut int spins = 0;
                  while spins < 200 {
                    rt cooperate;
                    spins = spins + 1;
                  }
                  block {
                    val g = produced.lock();
                    stdio.stdout.write("produced=");
                    stdio.stdout.write(g.count);
                  }
                  producer.cancel();
                  await producer.get_done();
                  // Finish the stage: a pending channel operation left at exit
                  // keeps its process-wide registration.
                  input.close();
                  stdio.stdout.write("|");
                  stdio.stdout.write(readch output);
                  stdio.stdout.write(readch output);
                  stdio.stdout.write(readch output);
                  stdio.stdout.write("|stage=");
                  stdio.stdout.write(await stage);
                }
                """));
    }

    /** The awaiting task owns the stage it started: children unwind and output closes before get_done. */
    @Test
    void cancellingTheParentRetiresAndClosesTheChannelStageFirst() throws Exception {
        assertEquals("dd#cancelled|closed=true", run("""
                susp fnc spin(int x): int {
                  defer stdio.stdout.write("d");
                  loop { rt cooperate; }
                  return x;
                }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(8);
                  val Channel<int> output = Channel.new<int>(8);
                  writech input, 1;
                  writech input, 2;
                  writech input, 3;
                  let Future<void> parent = task {
                    val n = await future.map_limit(input, 2, spin, output);
                    stdio.stdout.write("never");
                    return;
                  };
                  let mut int i = 0;
                  while i < 30 {
                    rt cooperate;
                    i = i + 1;
                  }
                  parent.cancel();
                  stdio.stdout.write(await parent.get_done());
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(output.is_closed());
                }
                """));
    }

    @Test
    void channelStageRejectsNonChannelEndsStatically() {
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                susp fnc id(int x): int { return x; }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(1);
                  stdio.stdout.write(await future.map_limit(input, 2, id, 7));
                }
                """));
        assertTrue(rejected.getMessage().contains("argument 4 has type INT but expected Named[name=Channel"),
                rejected.getMessage());
    }

    /** A full output must not hide a later worker's failure from the stage. */
    @Test
    void channelStageSeesAFailureWhileItsOutputIsFull() throws Exception {
        assertEquals("[Err(Error{message=late})]|closed=true", run("""
                susp fnc work(int x): int {
                  if x == 1; do return x; fi
                  let mut int i = 0;
                  while i < 50 {
                    rt cooperate;
                    i = i + 1;
                  }
                  throw! Error("late");
                }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(2);
                  val Channel<int> output = Channel.new<int>(0);
                  writech input, 1;
                  writech input, 2;
                  input.close();
                  val Future<int> stage = future.map_limit(input, 2, work, output);
                  stdio.stdout.write(await future.all_settled([stage]));
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(output.is_closed());
                }
                """));
    }

    /** Empty input: no worker runs, output still closes, count is 0. */
    @Test
    void channelStageWithEmptyInputClosesItsOutput() throws Exception {
        assertEquals("0|closed=true", run("""
                susp fnc id(int x): int { return x; }
                pub susp fnc main(): void {
                  val Channel<int> input = Channel.new<int>(1);
                  val Channel<int> output = Channel.new<int>(1);
                  input.close();
                  stdio.stdout.write(await future.map_limit(input, 3, id, output));
                  stdio.stdout.write("|closed=");
                  stdio.stdout.write(output.is_closed());
                }
                """));
    }

    private static final String IMPORT = "import module future from \"atto.std/future\";\n";

    private static String run(String source) throws Exception {
        return LinkedGuest.run(IMPORT + source);
    }

    private static void run(String source, ByteArrayOutputStream output) throws Exception {
        LinkedGuest.run(IMPORT + source, output);
    }

    private static final String ADD = """
            susp fnc add(int a, int b): int { rt cooperate; return a + b; }
            """;

    /**
     * Composition needs no virtual function member: every ordinary way to name
     * or capture a suspending operation fills a worker slot directly.
     */
    @Test
    void suspendingWorkersComposeWithoutVirtualFunctionMembers() throws Exception {
        String module = """
                define module ops as
                  pub susp fnc inc(int x): int { rt cooperate; return x + 10; }
                end
                """;
        for (String worker : new String[] {
                "ops.inc",
                "susp |int x| : int -> add(x, k)",
                "suspends |int x| : int -> { return add(x, k); }",
                "|int x| -> task { return add(x, k); }"}) {
            assertEquals("[11, 12, 13]", run(ADD + module + """
                    pub susp fnc main(): void {
                      const int k = 10;
                      stdio.stdout.write(await future.map_limit([1, 2, 3], 2, %s));
                    }
                    """.formatted(worker)), worker);
        }
        assertEquals("[1, 2, 13]", run(ADD + """
                susp fnc one(): int { rt cooperate; return 1; }
                fnc two(): int { return 2; }
                pub susp fnc main(): void {
                  const int k = 10;
                  stdio.stdout.write(await future.parallel_limit([one, two, susp || : int -> add(3, k)], 2));
                }
                """));
        assertEquals("21112", run(ADD + """
                pub susp fnc main(): void {
                  const int k = 10;
                  val Channel<int> a = Channel.new<int>(4);
                  val Channel<int> b = Channel.new<int>(4);
                  writech a, 1; writech a, 2; a.close();
                  stdio.stdout.write(await future.map_limit(a, 2, susp |int x| : int -> add(x, k), b));
                  stdio.stdout.write(readch b);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    @Test
    void aFailingSuspendingLambdaRetiresItsSiblingsBeforeAwaitReturns() throws Exception {
        assertEquals("ddcaught", run("""
                susp fnc step(int x): int {
                  defer(-> stdio.stdout.write("d"));
                  if x eq 2 do throw! new Error("boom"); fi
                  let mut int i = 0;
                  while i < 50 { rt cooperate; i = i + 1; }
                  return x;
                }
                pub susp fnc main(): void {
                  const int k = 0;
                  try {
                    stdio.stdout.write(await future.map_limit([1, 2, 3], 2, susp |int x| : int -> step(x + k)));
                  } catch (e) { stdio.stdout.write("caught"); }
                }
                """));
    }

    /** Workers run concurrently, so no worker may share a mutable local. */
    @Test
    void aSuspendingWorkerCannotShareAMutableCapture() {
        assertRejectedBeforeRunning("E_MOVED", """
                pub susp fnc main(): void {
                  stdio.stdout.write("RAN");
                  let mut int c = 0;
                  await future.map_limit([1, 2], 2, susp |int x| : int -> { rt cooperate; c = c + x; return c; });
                  stdio.stdout.write(c);
                }
                """);
    }

    /** atto-spec EFFECT-001..005: a marker is never erased to fit an ordinary slot. */
    @Test
    void suspendingLambdasAreRejectedWhereSuspensionIsExcluded() {
        String lambda = "susp |int x| : int -> x + 1";
        for (String use : new String[] {
                "const (fnc(int) => int) f = " + lambda + ";",
                "stdio.stdout.write(apply(" + lambda + ", 1));",
                "stdio.stdout.write([1].map(" + lambda + "));",
                "const Option<int> o = Some(1); stdio.stdout.write(o.map(" + lambda + "));",
                "let Future<int> f = task { return 1; }; stdio.stdout.write(await f.map(" + lambda + "));",
                "val Channel<int> c = Channel.new<int>(1);"
                        + " stdio.stdout.write(await Stream.from_ch(c).map(" + lambda + ").collect(1));"}) {
            assertRejectedBeforeRunning("E_EFFECT", """
                    fnc apply(fnc(int) => int f, int x): int { return f(x); }
                    pub susp fnc main(): void { stdio.stdout.write("RAN"); %s }
                    """.formatted(use));
        }
    }

    @Test
    void workerInputsAndResultsAreTypedStatically() throws Exception {
        String fns = """
                fnc inc(int x): int { return x + 1; }
                fnc add(int a, int b): int { return a + b; }
                fnc shout(string s): string { return s; }
                susp fnc hush(string s): string { rt cooperate; return s; }
                fnc nop(int x): void { return; }
                fnc one(): int { return 1; }
                """;
        String channels = """
                val Channel<int> a = Channel.new<int>(1);
                val Channel<int> b = Channel.new<int>(1);
                val Channel<string> s = Channel.new<string>(1);
                """;
        String[][] cases = {
                {"INT vs STRING", "await future.map_limit([1], 1, shout);"},
                {"INT vs STRING", "await future.map_limit([1], 1, hush);"},
                {"cannot infer generic parameter(s) [U]", "await future.map_limit([1], 1, add);"},
                {"expected ListType[element=STRING]",
                        "const List<string> r = await future.map_limit([1], 1, inc);"},
                {"expected ListType[element=STRING]",
                        "const List<string> r = await future.parallel_limit([one, one], 1);"},
                {"cannot infer generic parameter(s) [U]", "await future.parallel_limit([inc], 1);"},
                {"INT vs STRING", "await future.map_limit(a, 1, shout, s);"},
                {"INT vs STRING", "await future.map_limit(a, 1, inc, s);"},
                {"VOID vs INT", "await future.map_limit(a, 1, nop, b);"},
                {"'VOID' cannot be handed to a task", "await future.map_limit([1], 1, nop);"}};
        for (String[] c : cases) {
            assertRejectedBeforeRunning(c[0], fns
                    + "pub susp fnc main(): void { stdio.stdout.write(\"RAN\"); " + channels + c[1] + " }");
        }
        assertEquals("[2, 3][1, 1]", run(fns + """
                pub susp fnc main(): void {
                  const List<int> mapped = await future.map_limit([1, 2], 2, inc);
                  const List<int> stepped = await future.parallel_limit([one, one], 2);
                  stdio.stdout.write(mapped);
                  stdio.stdout.write(stepped);
                }
                """));
    }

    @Test
    void channelStageRefusesOneChannelAsBothEnds() {
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                fnc inc(int x): int { return x + 1; }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(1);
                  stdio.stdout.write(await future.map_limit(a, 1, inc, a));
                }
                """));
        assertTrue(rejected.getMessage().contains("requires two different channels"), rejected.getMessage());
    }

    /** The shared module owns these operations; the compiler has no second copy. */
    @Test
    void theFutureNamespaceHasNoLibraryCombinators() {
        for (String call : new String[] {"all_settled([one()])", "any([one()])",
                "map_limit([1], 1, inc)", "parallel_limit([two], 1)"}) {
            RuntimeException rejected = assertThrows(RuntimeException.class, () -> run("""
                    fnc inc(int x): int { return x + 1; }
                    fnc one(): Future<int> { return task { return 1; }; }
                    fnc two(): int { return 2; }
                    pub susp fnc main(): void { await Future.%s; }
                    """.formatted(call)), call);
            assertTrue(rejected.getMessage().contains("atto.std/future"), rejected.getMessage());
        }
    }

    private static void assertRejectedBeforeRunning(String diagnostic, String source) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RuntimeException rejected = assertThrows(RuntimeException.class, () -> run(source, output), source);
        assertTrue(rejected.getMessage().contains(diagnostic), source + "\n" + rejected.getMessage());
        assertEquals("", output.toString(StandardCharsets.UTF_8), source);
    }
}
