package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Guest tests for Stream.merge and Stream.zip (atto-spec language/iterator-stream-lazy-v1.md). */
@Timeout(30)
final class StreamCombineGuestTest {
    /** Ready sources take turns. */
    @Test
    void mergeFair() throws Exception {
        assertEquals("Ok([1, 10, 2, 20, 3, 30])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).collect(10));
                }
                """));
    }

    /** A finished source leaves the rotation. */
    @Test
    void mergeUneven() throws Exception {
        assertEquals("Ok([1, 10, 20, 30])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).collect(10));
                }
                """));
    }

    /** An empty source does not end the merge. */
    @Test
    void mergeEmptySource() throws Exception {
        assertEquals("Ok([10])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  b.close();
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).collect(10));
                }
                """));
    }

    /** One source is allowed. */
    @Test
    void mergeOne() throws Exception {
        assertEquals("Ok([1, 2])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  a.close();
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a)]).collect(10));
                }
                """));
    }

    /** A silent source does not hold back a ready one. */
    @Test
    void mergeReadyFirst() throws Exception {
        assertEquals("Some(10)Some(20)Some(1)true", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  b.close();
                  val it = Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).async_iter();
                  val x = await it.next();
                  val y = await it.next();
                  stdio.stdout.write(x.value);
                  stdio.stdout.write(y.value);
                  writech a, 1;
                  a.close();
                  val z = await it.next();
                  val last = await it.next();
                  stdio.stdout.write(z.value);
                  stdio.stdout.write(last.done);
                  await it.close();
                }
                """));
    }

    /** Sources and the result may carry operators. */
    @Test
    void mergeOps() throws Exception {
        assertEquals("Ok([100, 20, 200, 30])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a).map(|int x| -> x * 100), Stream.from_ch(b).filter(|int x| -> x > 10)]).take(4).collect(10));
                }
                """));
    }

    /** A merged Stream can be merged again. */
    @Test
    void mergeNested() throws Exception {
        assertEquals("73", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  val Channel<int> c = Channel.new<int>(8);
                  writech c, 7;
                  c.close();
                  stdio.stdout.write(await Stream.merge([Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]), Stream.from_ch(c)]).fold(0, |int s, int x| -> s + x));
                }
                """));
    }

    /** No item is lost or repeated with two live producers. */
    @Test
    void mergeProducers() throws Exception {
        assertEquals("249500", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(0);
                  val Channel<int> b = Channel.new<int>(1);
                  let Future<void> pa = task {
                    let mut int i = 0;
                    while i < 500 {
                      writech a, i;
                      i = i + 1;
                    }
                    a.close();
                    return;
                  };
                  let Future<void> pb = task {
                    let mut int i = 0;
                    while i < 500 {
                      writech b, i;
                      i = i + 1;
                    }
                    b.close();
                    return;
                  };
                  stdio.stdout.write(await Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).fold(0, |int s, int x| -> s + x));
                  await pa;
                  await pb;
                }
                """));
    }

    /** One failing source fails the merge. */
    @Test
    void mergeFailure() throws Exception {
        assertEquals("[Err(Error{message=two})]", run("""
                fnc bad(int x): int {
                  if x == 2; do throw! Error("two"); fi
                  return x;
                }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  stdio.stdout.write(await Future.all_settled([Stream.merge([Stream.from_ch(a).map(bad), Stream.from_ch(b)]).fold(0, |int s, int x| -> s + x)]));
                }
                """));
    }

    /** Cancelling leaves no reader that could take later items. */
    @Test
    void mergeCancel() throws Exception {
        assertEquals("d#cancelled12", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  val Channel<int> b = Channel.new<int>(8);
                  let Future<void> t = task {
                    defer stdio.stdout.write("d");
                    val n = await Stream.merge([Stream.from_ch(a).map(|int x| -> x), Stream.from_ch(b)]).fold(0, |int s, int x| -> s + x);
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech a, 1;
                  writech b, 2;
                  stdio.stdout.write(readch a);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** Ownership survives callbacks and a chain evaluated in several steps. */
    @Test
    void mergeCancelThroughChainedCallbacks() throws Exception {
        assertEquals("d#cancelled12", run("""
                fnc pick(int x): int { return x; }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  val Channel<int> b = Channel.new<int>(8);
                  let Future<void> t = task {
                    defer stdio.stdout.write("d");
                    val n = await Stream.merge([Stream.from_ch(a).filter(|int x| -> x > 0).map(|int x| -> pick(x)), Stream.from_ch(b)]).map(|int x| -> pick(x)).collect(4);
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech a, 1;
                  writech b, 2;
                  stdio.stdout.write(readch a);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** The same holds for a single awaited pull. */
    @Test
    void mergeCancelNext() throws Exception {
        assertEquals("#cancelled12", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  val Channel<int> b = Channel.new<int>(8);
                  let Future<void> t = task {
                    val it = Stream.merge([Stream.from_ch(a).map(|int x| -> x), Stream.from_ch(b)]).async_iter();
                    val step = await it.next();
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech a, 1;
                  writech b, 2;
                  stdio.stdout.write(readch a);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** A ready first source means the second is not read. */
    @Test
    void mergeRelease() throws Exception {
        assertEquals("Some(1)210", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  val it = Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]).async_iter();
                  val x = await it.next();
                  await it.close();
                  stdio.stdout.write(x.value);
                  stdio.stdout.write(readch a);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** zip builds tuples of mixed types. */
    @Test
    void zipPairs() throws Exception {
        assertEquals("Ok([(1, x), (2, y), (3, z)])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<string> b = Channel.new<string>(8);
                  writech b, "x";
                  writech b, "y";
                  writech b, "z";
                  b.close();
                  stdio.stdout.write(await Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).collect(10));
                }
                """));
    }

    /** When the left source ends, nothing is taken from the right. */
    @Test
    void zipShortest() throws Exception {
        assertEquals("Ok([(1, 10), (2, 20)])|left=30", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  stdio.stdout.write(await Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).collect(10));
                  stdio.stdout.write("|left=");
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** When the right source ends, one left item has been consumed. */
    @Test
    void zipRightShort() throws Exception {
        assertEquals("Ok([(1, 10)])|left=3", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  b.close();
                  stdio.stdout.write(await Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).collect(10));
                  stdio.stdout.write("|left=");
                  stdio.stdout.write(readch a);
                }
                """));
    }

    /** zip accepts more than two sources. */
    @Test
    void zipThree() throws Exception {
        assertEquals("Ok([(1, 10, true), (2, 20, false)])", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  val Channel<bool> c = Channel.new<bool>(8);
                  writech c, true;
                  writech c, false;
                  c.close();
                  stdio.stdout.write(await Stream.zip(Stream.from_ch(a), Stream.from_ch(b), Stream.from_ch(c)).collect(10));
                }
                """));
    }

    /** Rows destructure in a loop. */
    @Test
    void zipLoop() throws Exception {
        assertEquals("11 22 33 ", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  for await const row of Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).async_iter() {
                    val (x, y) = row;
                    stdio.stdout.write(x + y);
                    stdio.stdout.write(" ");
                  }
                }
                """));
    }

    /** Rows flow through operators. */
    @Test
    void zipMap() throws Exception {
        assertEquals("Ok([11, 22, 33])", run("""
                fnc sum((int, int) row): int {
                  val (x, y) = row;
                  return x + y;
                }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  stdio.stdout.write(await Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).map(sum).collect(10));
                }
                """));
    }

    /** Cancelling a half-built row revokes the open pull. */
    @Test
    void zipCancel() throws Exception {
        assertEquals("#cancelled23", run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  val Channel<int> b = Channel.new<int>(8);
                  let Future<void> t = task {
                    val r = await Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).collect(5);
                    return;
                  };
                  let mut int i = 0;
                  while i < 300 {
                    rt cooperate;
                    i = i + 1;
                  }
                  t.cancel();
                  stdio.stdout.write(await t.get_done());
                  writech a, 2;
                  writech b, 3;
                  stdio.stdout.write(readch a);
                  stdio.stdout.write(readch b);
                }
                """));
    }

    /** Rejected: an empty list. */
    @Test
    void rejectsMergeEmpty() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val s = Stream.merge([]);
                }
                """));
        assertTrue(e.getMessage().contains("Stream.merge expects a nonempty"), e.getMessage());
    }

    /** Rejected: mixed element types. */
    @Test
    void rejectsMergeMixed() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  a.close();
                  val Channel<string> b = Channel.new<string>(8);
                  writech b, "x";
                  b.close();
                  val s = Stream.merge([Stream.from_ch(a), Stream.from_ch(b)]);
                }
                """));
        assertTrue(e.getMessage().contains("with one element type"), e.getMessage());
    }

    /** Rejected: channels instead of Streams. */
    @Test
    void rejectsMergeChan() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  a.close();
                  val s = Stream.merge([a]);
                }
                """));
        assertTrue(e.getMessage().contains("Stream.merge expects"), e.getMessage());
    }

    /** Rejected: one Stream value used twice. */
    @Test
    void rejectsMergeSame() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  a.close();
                  val s = Stream.from_ch(a);
                  val it = Stream.merge([s, s]).async_iter();
                }
                """));
        assertTrue(e.getMessage().contains("E_MOVED"), e.getMessage());
    }

    /** Rejected: two views of one source. */
    @Test
    void rejectsMergeLease() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  val s = Stream.from_ch(a);
                  val it = Stream.merge([s.map(|int x| -> x), s.map(|int x| -> x)]).async_iter();
                }
                """));
        assertTrue(e.getMessage().contains("E_STREAM_LEASE"), e.getMessage());
    }

    /** Rejected: a single source. */
    @Test
    void rejectsZipOne() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  a.close();
                  val s = Stream.zip(Stream.from_ch(a));
                }
                """));
        assertTrue(e.getMessage().contains("two or more Streams"), e.getMessage());
    }

    /** Rejected: a row is a tuple. */
    @Test
    void rejectsZipType() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(8);
                  writech a, 1;
                  writech a, 2;
                  writech a, 3;
                  a.close();
                  val Channel<int> b = Channel.new<int>(8);
                  writech b, 10;
                  writech b, 20;
                  writech b, 30;
                  b.close();
                  for await const row of Stream.zip(Stream.from_ch(a), Stream.from_ch(b)).async_iter() {
                    val int n = row;
                  }
                }
                """));
        assertTrue(e.getMessage().contains("expected INT"), e.getMessage());
    }

    private static String run(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "stream-combine.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
