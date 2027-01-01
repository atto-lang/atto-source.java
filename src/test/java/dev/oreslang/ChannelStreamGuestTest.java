package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Guest tests for Stream.from_ch (atto-spec language/iterator-stream-lazy-v1.md). */
@Timeout(20)
final class ChannelStreamGuestTest {
    /** for await ends when the channel is closed and drained. */
    @Test
    void streamForAwait() throws Exception {
        assertEquals("1 2 3 |end", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  let Future<void> producer = task {
                    writech ch, 1;
                    writech ch, 2;
                    writech ch, 3;
                    ch.close();
                    return;
                  };
                  val it = Stream.from_ch(ch).async_iter();
                  for await const v of it {
                    stdio.stdout.write(v);
                    stdio.stdout.write(" ");
                  }
                  stdio.stdout.write("|end");
                  await producer;
                }
                """));
    }

    /** Explicit pulls; DONE is sticky and close is idempotent. */
    @Test
    void streamTyped() throws Exception {
        assertEquals("123|done=true", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  let Future<void> producer = task {
                    writech ch, 1;
                    writech ch, 2;
                    writech ch, 3;
                    ch.close();
                    return;
                  };
                  val Stream<int> s = Stream.from_ch(ch);
                  val AsyncIterator<int> it = s.async_iter();
                  loop {
                    val step = await it.next();
                    if step.done; do break; fi
                    stdio.stdout.write(step.value.unwrap());
                  }
                  val again = await it.next();
                  stdio.stdout.write("|done=");
                  stdio.stdout.write(again.done);
                  await it.close();
                  await it.close();
                  await producer;
                }
                """));
    }

    /** A None item is data, never end of stream. */
    @Test
    void streamNoneIsData() throws Exception {
        assertEquals("Some(1)NoneSome(3)|n=3", run("""
                pub susp fnc main(): void {
                  val Channel<Option<int>> ch = Channel.new<Option<int>>(4);
                  writech ch, Some(1);
                  writech ch, None;
                  writech ch, Some(3);
                  ch.close();
                  val it = Stream.from_ch(ch).async_iter();
                  let mut int n = 0;
                  for await const v of it {
                    stdio.stdout.write(v);
                    n = n + 1;
                  }
                  stdio.stdout.write("|n=");
                  stdio.stdout.write(n);
                }
                """));
    }

    /** Leaving the loop releases the lease and does not close or drain the borrowed channel. */
    @Test
    void streamBreak() throws Exception {
        assertEquals("12|open=true|next=Some(3)", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1;
                  writech ch, 2;
                  writech ch, 3;
                  val s = Stream.from_ch(ch);
                  val it = s.async_iter();
                  for await const v of it {
                    stdio.stdout.write(v);
                    if v == 2; do break; fi
                  }
                  stdio.stdout.write("|open=");
                  stdio.stdout.write(!ch.is_closed());
                  val rest = s.async_iter();
                  val step = await rest.next();
                  stdio.stdout.write("|next=");
                  stdio.stdout.write(step.value);
                }
                """));
    }

    /** At most one outstanding pull; the first still completes. */
    @Test
    void streamConcurrent() throws Exception {
        String out = run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val it = Stream.from_ch(ch).async_iter();
                  val first = it.next();
                  val second = it.next();
                  stdio.stdout.write(await Future.settle(second));
                  writech ch, 7;
                  val step = await first;
                  stdio.stdout.write(step.value);
                }
                """);
        assertTrue(out.startsWith("Err(") && out.contains("E_CONCURRENT_PULL") && out.endsWith("Some(7)"), out);
    }

    /** close cancels the pending pull, and later items stay in the channel. */
    @Test
    void streamClosePending() throws Exception {
        assertEquals("Err(#cancelled)5", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val it = Stream.from_ch(ch).async_iter();
                  val pending = it.next();
                  await it.close();
                  stdio.stdout.write(await Future.settle(pending));
                  writech ch, 5;
                  stdio.stdout.write(readch ch);
                }
                """));
    }

    /** Cancelling the reader task revokes its pull without taking later items. */
    @Test
    void streamCancel() throws Exception {
        assertEquals("1d#cancelled9", run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  let Future<void> t = task {
                    defer stdio.stdout.write("d");
                    val it = Stream.from_ch(ch).async_iter();
                    for await const v of it {
                      stdio.stdout.write(v);
                    }
                    stdio.stdout.write("never");
                    return;
                  };
                  writech ch, 1;
                  let mut int i = 0;
                  while i < 200 {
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

    /** A stage closing its output ends the downstream loop. */
    @Test
    void streamPipeline() throws Exception {
        assertEquals("2 4 6 8 |count=4", LinkedGuest.run("""
                import module future from "atto.std/future";
                susp fnc dbl(int x): int { rt cooperate; return x * 2; }
                pub susp fnc main(): void {
                  val Channel<int> a = Channel.new<int>(1);
                  val Channel<int> b = Channel.new<int>(1);
                  let Future<void> producer = task {
                    let mut int i = 1;
                    while i <= 4 {
                      writech a, i;
                      i = i + 1;
                    }
                    a.close();
                    return;
                  };
                  val stage = future.map_limit(a, 2, dbl, b);
                  for await const v of Stream.from_ch(b).async_iter() {
                    stdio.stdout.write(v);
                    stdio.stdout.write(" ");
                  }
                  stdio.stdout.write("|count=");
                  stdio.stdout.write(await stage);
                  await producer;
                }
                """));
    }

    /** One active iterator per Stream. */
    @Test
    void streamLeaseIsRejected() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val s = Stream.from_ch(ch);
                  val a = s.async_iter();
                  val b = s.async_iter();
                }
                """));
        assertTrue(e.getMessage().contains("E_STREAM_LEASE"), e.getMessage());
    }

    /** Only a Channel can back from_ch. */
    @Test
    void streamNotChannelIsRejected() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val s = Stream.from_ch([1, 2]);
                }
                """));
        assertTrue(e.getMessage().contains("Stream.from_ch expects a Channel"), e.getMessage());
    }

    /** A Stream is not itself an iterator. */
    @Test
    void streamStreamDirectIsRejected() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  for await const v of Stream.from_ch(ch) {
                    stdio.stdout.write(v);
                  }
                }
                """));
        assertTrue(e.getMessage().contains("use stream.async_iter()"), e.getMessage());
    }

    /** An iterator cannot be captured by another task. */
    @Test
    void streamTaskCaptureIsRejected() {
        PolyglotException e = assertThrows(PolyglotException.class, () -> run("""
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val it = Stream.from_ch(ch).async_iter();
                  let Future<void> t = task {
                    val step = await it.next();
                    return;
                  };
                }
                """));
        assertTrue(e.getMessage().contains("E_TASK_CAPTURE"), e.getMessage());
    }

    /** A program may still declare its own Stream type. */
    @Test
    void userDeclaredStreamShadowsTheNamespace() throws Exception {
        assertEquals("4", run("""
                define class Stream as
                  pub let int n = 4;
                end
                pub susp fnc main(): void {
                  val s = new Stream();
                  stdio.stdout.write(s.n);
                }
                """));
    }

    private static String run(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "channel-stream.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
