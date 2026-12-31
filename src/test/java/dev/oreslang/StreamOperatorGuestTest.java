package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Guest tests for lazy Stream operators (atto-spec language/iterator-stream-lazy-v1.md). */
@Timeout(30)
final class StreamOperatorGuestTest {
    /** filter, map and take compose in order. */
    @Test
    void opChain() throws Exception {
        assertEquals("20 40 |end", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  writech ch, 5;
                  writech ch, 6;
                  ch.close();
                  for await const v of Stream.from_ch(ch).filter(|int x| -> Integer.rem(x, 2) == 0).map(|int x| -> x * 10).take(2).async_iter() {
                    stdio.stdout.write(v);
                    stdio.stdout.write(" ");
                  }
                  stdio.stdout.write("|end");
                }
                """));
    }

    /** The map parameter type is inferred from the element. */
    @Test
    void opInfer() throws Exception {
        assertEquals("Ok([2, 3, 4])", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).map(|x| -> x + 1).collect(5));
                }
                """));
    }

    /** map may change the element type. */
    @Test
    void opTypeChange() throws Exception {
        assertEquals("Ok([false, true, true])", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).map(|int x| -> x > 1).collect(5));
                }
                """));
    }

    /** skip then take. */
    @Test
    void opSkipTake() throws Exception {
        assertEquals("Ok([3, 4, 5])", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  writech ch, 5;
                  writech ch, 6;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).skip(2).take(3).collect(10));
                }
                """));
    }

    /** take never pulls past its count. */
    @Test
    void opTakeLazy() throws Exception {
        assertEquals("Ok([1, 2])|left=3", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  stdio.stdout.write(await Stream.from_ch(ch).take(2).collect(10));
                  stdio.stdout.write("|left=");
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** take(0) reads nothing. */
    @Test
    void opTakeZero() throws Exception {
        assertEquals("Ok([])1", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  stdio.stdout.write(await Stream.from_ch(ch).take(0).collect(10));
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** fold is a sequential left reduction. */
    @Test
    void opFold() throws Exception {
        assertEquals("110", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).fold(100, |int acc, int x| -> acc + x));
                }
                """));
    }

    /** fold of an empty stream is the initial value. */
    @Test
    void opFoldEmpty() throws Exception {
        assertEquals("7", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).fold(7, |int acc, int x| -> acc + x));
                }
                """));
    }

    /** Exactly max_items is success. */
    @Test
    void opCollectExact() throws Exception {
        assertEquals("Ok([1, 2, 3])", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).collect(3));
                }
                """));
    }

    /** Overflow pulls one extra item, then reports an error, never a truncated success. */
    @Test
    void opCollectOver() throws Exception {
        assertEquals("Err(Error(CollectLimitExceeded: E_COLLECT_LIMIT: Stream.collect found more than 3 items))|left=5", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  writech ch, 5;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).collect(3));
                  stdio.stdout.write("|left=");
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** flat_map removes one layer, in order. */
    @Test
    void opFlatMap() throws Exception {
        assertEquals("Ok([2, 11, 3, 21, 4, 31])", run("""
                fnc pair(int x): Stream<int> {
                  val Channel<int> c = Channel.new<int>(2);
                  val ignored1 = try writech c, x;
                  val ignored2 = try writech c, x * 10;
                  c.close();
                  return Stream.from_ch(c);
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).flat_map(pair).map(|int x| -> x + 1).collect(10));
                }
                """));
    }

    /** take before flat_map bounds sources; after it, bounds results. */
    @Test
    void opFlatTake() throws Exception {
        assertEquals("Ok([1, 10])Ok([2, 20, 3])", run("""
                fnc pair(int x): Stream<int> {
                  val Channel<int> c = Channel.new<int>(2);
                  val ignored1 = try writech c, x;
                  val ignored2 = try writech c, x * 10;
                  c.close();
                  return Stream.from_ch(c);
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).take(1).flat_map(pair).collect(10));
                  stdio.stdout.write(await Stream.from_ch(ch).flat_map(pair).take(3).collect(10));
                }
                """));
    }

    /** No callback runs before the first pull. */
    @Test
    void opLazy() throws Exception {
        assertEquals("built|iter|fSome(1)", run("""
                fnc seen(int x): int {
                  stdio.stdout.write("f");
                  return x;
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  val s = Stream.from_ch(ch).map(seen);
                  stdio.stdout.write("built|");
                  val it = s.async_iter();
                  stdio.stdout.write("iter|");
                  val step = await it.next();
                  stdio.stdout.write(step.value);
                  await it.close();
                }
                """));
    }

    /** A callback failure is sticky. */
    @Test
    void opThrows() throws Exception {
        assertEquals("[Ok(Step[done=false, value=1])][Err(Error{message=two})][Err(Error{message=two})]", run("""
                fnc bad(int x): int {
                  if x == 2; do throw! Error("two"); fi
                  return x;
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  ch.close();
                  val it = Stream.from_ch(ch).map(bad).async_iter();
                  stdio.stdout.write(await Future.all_settled([it.next()]));
                  stdio.stdout.write(await Future.all_settled([it.next()]));
                  stdio.stdout.write(await Future.all_settled([it.next()]));
                  await it.close();
                }
                """));
    }

    /** A recursive callback is awaited internally. */
    @Test
    void opRecursive() throws Exception {
        assertEquals("Ok([1, 2, 6, 24, 120])", run("""
                fnc fact(int n): int {
                  if n < 2; do return 1; fi
                  return n * fact(n - 1);
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  writech ch, 5;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).map(fact).collect(9));
                }
                """));
    }

    /** Cancelling the consumer of a terminal frees the channel read. */
    @Test
    void opCancel() throws Exception {
        assertEquals("d#cancelled9", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  let Future<void> t = task {
                    defer stdio.stdout.write("d");
                    val n = await Stream.from_ch(ch).map(|int x| -> x + 1).fold(0, |int a, int x| -> a + x);
                    stdio.stdout.write("never");
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech ch, 9;
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** Cancelling a task awaiting next revokes that pull. */
    @Test
    void opCancelNext() throws Exception {
        assertEquals("#cancelled9", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  let Future<void> t = task {
                    val it = Stream.from_ch(ch).map(|int x| -> x + 1).async_iter();
                    val step = await it.next();
                    stdio.stdout.write("never");
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech ch, 9;
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** Early exit releases the lease; the source resumes at the next item. */
    @Test
    void opBreak() throws Exception {
        assertEquals("24Some(3)", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  writech ch, 4;
                  writech ch, 5;
                  val s = Stream.from_ch(ch);
                  for await const v of s.map(|int x| -> x * 2).async_iter() {
                    stdio.stdout.write(v);
                    if v == 4; do break; fi
                  }
                  val step = await s.async_iter().next();
                  stdio.stdout.write(step.value);
                }
                """));
    }

    /** close cancels the pending pull. */
    @Test
    void opClosePending() throws Exception {
        assertEquals("[Err(#cancelled)]5", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val it = Stream.from_ch(ch).map(|int x| -> x).async_iter();
                  val pending = it.next();
                  await it.close();
                  stdio.stdout.write(await Future.all_settled([pending]));
                  writech ch, 5;
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** Overlapping pulls are rejected; the first completes. */
    @Test
    void opConcurrent() throws Exception {
        String out = run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val it = Stream.from_ch(ch).map(|int x| -> x).async_iter();
                  val first = it.next();
                  val second = it.next();
                  stdio.stdout.write(await Future.all_settled([second]));
                  writech ch, 7;
                  val step = await first;
                  stdio.stdout.write(step.value);
                  await it.close();
                }
                """);
        assertTrue(out.contains("E_CONCURRENT_PULL") && out.endsWith("Some(7)"), out);
    }

    /** None is data to every operator. */
    @Test
    void opNoneData() throws Exception {
        assertEquals("Ok([None])", run("""
                pub susp fnc main(): void {
                  val Channel<Option<int>> ch = Channel.new<Option<int>>(4);
                  writech ch, Some(1);
                  writech ch, None;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).filter(|Option<int> x| -> x.is_none()).collect(5));
                }
                """));
    }

    /** Many rejected items, constant state. */
    @Test
    void opLong() throws Exception {
        assertEquals("10000", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(8);
                  let Future<void> p = task {
                    let mut int i = 0;
                    while i < 5000 {
                      writech ch, i;
                      i = i + 1;
                    }
                    ch.close();
                    return;
                  };
                  stdio.stdout.write(await Stream.from_ch(ch).filter(|int x| -> Integer.rem(x, 1000) == 0).fold(0, |int a, int x| -> a + x));
                  await p;
                }
                """));
    }

    /** flat_map accepts an async generator. */
    @Test
    void opFlatGen() throws Exception {
        assertEquals("Ok([1, 1, 2, 2])", run("""
                async gen* twice(int x): AsyncIterator<int> {
                  yield x;
                  yield x;
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1;
                  writech ch, 2;
                  ch.close();
                  stdio.stdout.write(await Stream.from_ch(ch).flat_map(twice).collect(10));
                }
                """));
    }

    /** Rejected: negative count. */
    @Test
    void rejectsCount() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).take(-1);
                }
                """));
        assertTrue(e.getMessage().contains("requires a nonnegative int"), e.getMessage());
    }

    /** Rejected: non-bool predicate. */
    @Test
    void rejectsPred() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).filter(|int x| -> x + 1);
                }
                """));
        assertTrue(e.getMessage().contains("predicate must return bool"), e.getMessage());
    }

    /** Rejected: Future-returning callback. */
    @Test
    void rejectsFuture() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                fnc later(int x): Future<int> {
                  let Future<int> t = task { return 1; };
                  return t;
                }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).map(later);
                }
                """));
        assertTrue(e.getMessage().contains("E_STREAM_CALLBACK_EFFECT"), e.getMessage());
    }

    /** Rejected: suspending callback. */
    @Test
    void rejectsSusp() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                susp fnc slow(int x): int { rt cooperate; return x; }
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).map(slow);
                }
                """));
        assertTrue(e.getMessage().contains("cannot be used as a first-class callable"), e.getMessage());
    }

    /** Rejected: wrong callback parameter. */
    @Test
    void rejectsElem() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).map(|string x| -> x);
                }
                """));
        assertTrue(e.getMessage().contains("expected STRING"), e.getMessage());
    }

    /** Rejected: non-stream flat_map. */
    @Test
    void rejectsFlat() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch).flat_map(|int x| -> x);
                }
                """));
        assertTrue(e.getMessage().contains("must return Stream<U>"), e.getMessage());
    }

    /** Rejected: derived streams share one lease. */
    @Test
    void rejectsLease() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  val s = Stream.from_ch(ch);
                  val a = s.async_iter();
                  val b = s.map(|int x| -> x).async_iter();
                }
                """));
        assertTrue(e.getMessage().contains("E_STREAM_LEASE"), e.getMessage());
    }

    /** Rejected: operator result type is checked. */
    @Test
    void rejectsType() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(16);
                  writech ch, 1;
                  ch.close();
                  for await const v of Stream.from_ch(ch).map(|int x| -> x > 0).async_iter() {
                    val int n = v;
                  }
                }
                """));
        assertTrue(e.getMessage().contains("expected INT"), e.getMessage());
    }

    private static String run(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "stream-operators.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
