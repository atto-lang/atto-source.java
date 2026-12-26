package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(10)
final class SourceTimerLanguageTest {
    private record Turn(ExecutionContext execution, OresScheduler scheduler, long dispatch, long clock) { }

    @Test
    void typedTimersResumeTheSameExecutionOnNewDispatchesWithoutAnExtraAwait() throws Exception {
        Map<String, Turn> turns = new LinkedHashMap<>();
        var output = new OutputStream() {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();

            @Override public synchronized void write(int value) {
                if (value == '\n') {
                    turns.put(line.toString(StandardCharsets.UTF_8).strip(), new Turn(
                            OresScheduler.currentExecutionContext(), OresScheduler.current(),
                            OresScheduler.currentDispatchId(), System.nanoTime()));
                    line.reset();
                } else {
                    line.write(value);
                }
            }
        };
        String program = """
                susp fnc sleeper(Duration delay): void {
                  await std.time.sleep(delay);
                  stdio.println("positive");
                  return;
                }
                pub susp fnc main(): void {
                  val Duration zero = 0ns;
                  stdio.println("before");
                  await sleep(zero);
                  stdio.println("first");
                  sleep_blocking(zero);
                  stdio.println("second");
                  await sleeper(20_000us);
                  stdio.println("after-call");
                  await process.sleep_async(1ms);
                  stdio.println("legacy-duration");
                  return;
                }
                """;
        try (Context context = Context.newBuilder(OresLanguage.ID).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "typed_timer.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals(List.of("before", "first", "second", "positive", "after-call", "legacy-duration"),
                List.copyOf(turns.keySet()));
        Turn before = turns.get("before");
        Turn first = turns.get("first");
        Turn second = turns.get("second");
        Turn positive = turns.get("positive");
        Turn afterCall = turns.get("after-call");
        assertNotNull(before.execution());
        assertNotNull(before.scheduler());
        for (Turn turn : turns.values()) {
            assertSame(before.execution(), turn.execution());
            assertSame(before.scheduler(), turn.scheduler());
            assertTrue(turn.dispatch() > 0);
        }
        assertNotEquals(before.dispatch(), first.dispatch());
        assertNotEquals(first.dispatch(), second.dispatch());
        assertNotEquals(second.dispatch(), positive.dispatch());
        assertTrue(positive.clock() - second.clock() >= 20_000_000);
        assertEquals(positive.dispatch(), afterCall.dispatch());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "-1ms", "1 ms", "1.5s", "1e3ms", "1__0ms", "2MS", "1fortnight",
            "18446744073709551616ns", "18446744073710ms"})
    void rejectsInvalidDurationOperands(String operand) {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "susp fnc wait_one(): void { await sleep(" + operand + "); return; }"));
    }

    @Test
    void acceptsExactUnsignedLimitsAndKeepsLocalSleepCallable() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                fnc sleep(int x): int { return x; }
                pub fnc main(): int { return sleep(42); }
                fnc max_duration(): Duration { return 18_446_744_073_709_551_615ns; }
                fnc duration_units(): Duration {
                  val Duration minutes = 3min;
                  val Duration seconds = 3s;
                  return 3h;
                }
                """));
    }

    @Test
    void requiresSuspensionEffectAndRejectsALiveLoan() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "fnc wrong(): void { sleep_blocking(0ns); return; }"));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "susp fnc wrong(): void { sleep(0ns); return; }"));
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                susp fnc wrong(): void {
                  val int owner = 42;
                  val live = rt borrow owner;
                  sleep_blocking(0ns);
                  stdio.println(live);
                  return;
                }
                """));
        assertTrue(failure.getMessage().contains("E_LOAN_SUSPEND"), failure::getMessage);
    }
}
