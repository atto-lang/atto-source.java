package dev.oreslang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** std/stream, std/timer and std/observable are the shared .atto modules, reached by a plain import. */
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
}
