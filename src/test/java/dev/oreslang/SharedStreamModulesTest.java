package dev.oreslang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** std/stream, std/timer, std/observable, std/async_io, std/stream_io and actor/request are the shared .atto modules, reached by a plain import. */
@Timeout(60)
final class SharedStreamModulesTest {
    private static final String CALLBACKS = """
            fnc twice(int x): int { return x * 2; }
            fnc digits(int acc, int x): int { return acc * 10 + x; }
            """;

    @Test
    void streamReadsAChannelLazily() throws Exception {
        assertEquals("24|1", LinkedGuest.run("import module stream from \"atto.std/stream\";\n" + CALLBACKS + """
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1; writech ch, 2; writech ch, 3;
                  val doubled = stream.map<int, int>(stream.from_ch<int>(ch), twice);
                  stdio.stdout.write(await stream.take<int>(take! doubled, 2).fold<int>(0, digits));
                  stdio.stdout.write("|");
                  val Option<int> left = try readch ch;
                  stdio.stdout.write(left.unwrap() - 2);
                }
                """));
    }

    @Test
    void requestAnswerFailsAStreamWithTheReasonOfTheActor() throws Exception {
        assertEquals("1 actor Squarer failed: two is bad", LinkedGuest.run("import module stream from \"atto.std/stream\";\n"
                + "import module request from \"atto.actor/request\";\n" + """
                define class Square implements UnaryRequest<int> as pub val int n; end
                define actor Squarer receives Square sends int as
                  susp receive(ActorMail<Square> mail): void {
                    val int n = mail.value.n;
                    if n == 2; do throw! new Error("two is bad"); fi
                    mail.respond_with(n * n).unwrap();
                  }
                end
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(2);
                  writech ch, 1; writech ch, 2;
                  val squarer = spawn Squarer();
                  val squares = stream.map_limit<int, int>(stream.from_ch<int>(ch), 1,
                    susp |int n| : int -> request.answer<int>(await squarer.send(new Square(n))));
                  try { for await (const n of squares) { stdio.stdout.write(n.to_string() + " "); } }
                  catch (e) { stdio.stdout.write(e.message); }
                  stop! squarer;
                }
                """));
    }

    @Test
    void timerBringsInTheOlderTimeModule() throws Exception {
        assertEquals("12", LinkedGuest.run("import module timer from \"atto.std/timer\";\n"
                + "import module time from \"atto.std/time\";\nimport module stream from \"atto.std/stream\";\n" + CALLBACKS + """
                pub susp fnc main(): void {
                  val ticks = timer.every(time.milliseconds(5).unwrap());
                  stdio.stdout.write(await stream.take<int>(take! ticks, 3).fold<int>(0, digits));
                }
                """));
    }

    @Test
    void observableRunsOverTheSharedStream() throws Exception {
        assertEquals("24", LinkedGuest.run("import module observable from \"atto.std/observable\";\n"
                + "import module stream from \"atto.std/stream\";\n" + CALLBACKS + """
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1; writech ch, 2;
                  ch.close();
                  val doubled = observable.map<int, int>(observable.from_ch<int>(ch), twice);
                  val seen = await doubled.subscribe();
                  stdio.stdout.write(await observable.values<int>(take! seen).fold<int>(0, digits));
                }
                """));
    }

    /** std/async_io moves items between sources and sinks that wait; std/stream_io turns a source into a stream and back. */
    @Test
    void sourcesThatWaitAndStreamsStandInForEachOther() throws Exception {
        assertEquals("3|1|false|24|12", LinkedGuest.run("import module async_io from \"atto.std/async_io\";\n"
                + "import module stream_io from \"atto.std/stream_io\";\nimport module stream from \"atto.std/stream\";\n"
                + CALLBACKS + """
                fnc numbers(int count): Channel<int> {
                  val Channel<int> ch = Channel.new<int>(8);
                  for (let int i = 1; i <= count; set i <- i + 1) do val written = try writech ch, i; done
                  ch.close();
                  return ch;
                }
                pub susp fnc main(): void {
                  val input = new async_io.ChannelSource<int>(numbers(4));
                  val output = new async_io.ChannelSink<int>(Channel.new<int>(4));
                  stdio.stdout.write((await async_io.copy<int>(input, output, 3)).unwrap());
                  stdio.stdout.write("|");
                  stdio.stdout.write((await async_io.copy<int>(input, output, 3)).unwrap());
                  output.close();
                  stdio.stdout.write("|");
                  stdio.stdout.write((await output.write(5)).unwrap());
                  stdio.stdout.write("|");
                  val items = stream_io.from_readable<int>(new async_io.ChannelSource<int>(numbers(2)));
                  stdio.stdout.write(await stream.map<int, int>(take! items, twice).fold<int>(0, digits));
                  stdio.stdout.write("|");
                  val source = new stream_io.StreamSource<int>(stream.take<int>(stream.from_ch<int>(numbers(5)), 2));
                  val all = (await async_io.collect<int>(source, 10)).unwrap();
                  stdio.stdout.write(digits(all.get(0), all.get(1)));
                }
                """));
    }

    @Test
    void writeLinesStillNeedsALineSource() {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> LinkedGuest.run("""
                import module stream from "atto.std/stream";
                pub susp fnc main(): void {
                  val Channel<string> ch = Channel.new<string>(1);
                  await stream.write_lines(ch, stdio.out);
                }
                """));
        assertTrue(refused.getMessage().contains("no admitted local terminal plan"), refused.getMessage());
    }

    /** One item is ready only after the first read was cancelled; the second read must still get it. */
    @Test
    void aCancelledReadLeavesTheItemInPlace() throws Exception {
        for (String source : new String[] {"stream.from_ch(ch)", "stream.map(stream.from_ch(ch), twice)",
                "stream.merge([stream.from_ch(ch)])"}) {
            String item = source.contains("twice") ? "14" : "7";
            assertEquals("Err(#cancelled)Some(" + item + ")", LinkedGuest.run(
                    "import module stream from \"atto.std/stream\";\n" + CALLBACKS + """
                    pub susp fnc main(): void {
                      val Channel<int> ch = Channel.new<int>(1);
                      val s = %s;
                      task scope {
                        let Future<int> reader = task { val late = await Future.settle(task { return readch ch; }); return 0; };
                        reader.cancel();
                        stdio.stdout.write(await Future.settle(reader));
                      }
                      writech ch, 7;
                      val step = await s.next();
                      stdio.stdout.write(step.item);
                    }
                    """.formatted(source)));
        }
    }

    /** Calling a suspending function held in a field owns the callee, as calling one by name does. */
    @Test
    void cancellingACallThroughAFieldCancelsTheCallee() throws Exception {
        assertEquals("Err(#cancelled)Some(7)", LinkedGuest.run("""
                define pub class Holder as
                  (susp fnc() => int) pull;
                  pub constructor(rebind (susp fnc() => int) pull) { self.pull = pull; return; }
                  pub susp fnc call(): int { return await self.pull(); }
                end
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(1);
                  let Future<int> reader = task {
                    val h = new Holder(susp || : int -> { return readch ch; });
                    return await h.call();
                  };
                  let mut int i = 0;
                  while i < 20 { rt cooperate; set i <- i + 1; }
                  reader.cancel();
                  stdio.stdout.write(await Future.settle(reader));
                  writech ch, 7;
                  set i <- 0;
                  while i < 20 { rt cooperate; set i <- i + 1; }
                  stdio.stdout.write(try readch ch);
                }
                """));
    }

    /** `for await` reads any object whose next() suspends and returns a step with item: Option<T>. */
    @Test
    void forAwaitReadsAnObjectWithASuspendingNext() throws Exception {
        assertEquals("12|Some(3)", LinkedGuest.run("import module stream from \"atto.std/stream\";\n" + """
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1; writech ch, 2; writech ch, 3;
                  val s = stream.from_ch(ch);
                  for await const v of s { stdio.stdout.write(v); if v == 2; do break; fi }
                  stdio.stdout.write("|");
                  val step = await s.next();
                  stdio.stdout.write(step.item);
                }
                """));
        RuntimeException refused = assertThrows(RuntimeException.class, () -> LinkedGuest.run("""
                define pub class Words as
                  pub constructor() { return; }
                  pub susp fnc next(): int { return 1; }
                end
                pub susp fnc main(): void {
                  val w = new Words();
                  for await const v of w { stdio.stdout.write(v); }
                }
                """));
        assertTrue(refused.getMessage().contains("needs next() to return a step with a field item: Option<T>"),
                refused.getMessage());
    }

    /** An imported function that takes a susp fnc is checked like any other, type arguments included. */
    @Test
    void importedFunctionsMayTakeASuspendingFunction() throws Exception {
        assertEquals("true", LinkedGuest.run("import module stream from \"atto.std/stream\";\n" + """
                pub susp fnc main(): void {
                  val s = stream.from_pull<int>(susp || : stream.Step<int> -> { return stream.ended<int>(); });
                  val step = await s.next();
                  stdio.stdout.write(step.ended);
                }
                """));
    }

    /** A chained call used to check `take! s` twice when the type arguments were left out. */
    @Test
    void aChainMayTakeAStreamWithoutTypeArguments() throws Exception {
        assertEquals("Ok([1, 2])", LinkedGuest.run("import module stream from \"atto.std/stream\";\n" + """
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  writech ch, 1; writech ch, 2; ch.close();
                  val s = stream.from_ch(ch);
                  stdio.stdout.write(await stream.take(take! s, 5).collect(5));
                }
                """));
        RuntimeException refused = assertThrows(RuntimeException.class, () -> LinkedGuest.run(
                "import module stream from \"atto.std/stream\";\n" + """
                pub susp fnc main(): void {
                  val Channel<int> ch = Channel.new<int>(4);
                  val s = stream.from_ch(ch);
                  stdio.stdout.write(await stream.take(take! s, 5).collect(5));
                  stdio.stdout.write(await stream.take(take! s, 5).collect(5));
                }
                """));
        assertTrue(refused.getMessage().contains("E_MOVED"), refused.getMessage());
    }

    @Test
    void theOldBuiltInNamesSayWhereTheyWent() {
        for (String old : new String[] {"Stream.from_ch(ch)", "Stream.merge([ch])", "Stream.zip(ch, ch)"}) {
            RuntimeException refused = assertThrows(RuntimeException.class, () -> LinkedGuest.run("""
                    pub susp fnc main(): void {
                      val Channel<int> ch = Channel.new<int>(1);
                      val s = %s;
                    }
                    """.formatted(old)));
            assertTrue(refused.getMessage().contains("import module stream from \"atto.std/stream\""),
                    refused.getMessage());
        }
    }
}
