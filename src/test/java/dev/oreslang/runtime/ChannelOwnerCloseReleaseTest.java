package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** A program that ends with a pending channel operation gives its process-wide slots back. */
@Timeout(60)
final class ChannelOwnerCloseReleaseTest {
    private static final String SPIN = """
              let mut int i = 0;
              while i < 300 { rt cooperate; set i <- i + 1; }
              stdio.stdout.write("end");
            }
            """;

    static Stream<Arguments> programs() {
        return Stream.of(
                Arguments.of("unawaited read", """
                        pub fnc main(): void {
                          val Channel<int> a = Channel.new<int>(0);
                          val pending = nb readch a;
                          stdio.stdout.write("end");
                        }
                        """),
                Arguments.of("task stalled on a write", """
                        pub susp fnc main(): void {
                          val Channel<int> a = Channel.new<int>(0);
                          let Future<void> t = task {
                            writech a, 1;
                            return;
                          };
                        """ + SPIN),
                Arguments.of("task stalled on a merged stream", """
                        import module stream from "atto.std/stream";
                        pub susp fnc main(): void {
                          val Channel<int> a = Channel.new<int>(0);
                          val Channel<int> b = Channel.new<int>(0);
                          let Future<void> t = task {
                            val n = await stream.merge([stream.from_ch(a), stream.from_ch(b)]).fold(0, |int s, int x| -> s + x);
                            return;
                          };
                        """ + SPIN));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("programs")
    void endedProgramReleasesItsSlots(String name, String text, @TempDir Path directory) throws Exception {
        int before = ChannelRuntime.activeArmRegistrationsForTesting();
        for (int run = 0; run < 3; run++) {
            var output = new ByteArrayOutputStream();
            Path entry = Files.writeString(directory.resolve("main.atto"), text);
            LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                    Set.of(), Map.of(), output, new ByteArrayOutputStream());
            assertEquals("end", output.toString(StandardCharsets.UTF_8));
        }
        assertEquals(before, ChannelRuntime.activeArmRegistrationsForTesting());
    }

    @Test
    void closingASchedulerCancelsOnlyItsOwnOperations() {
        int before = ChannelRuntime.activeArmRegistrationsForTesting();
        var channel = new ChannelRuntime.Channel<Integer>(0);
        var host = channel.readAsync();
        var owned = new AtomicReference<OresFuture<Integer>>();
        var survivor = new AtomicReference<OresFuture<Integer>>();
        try (var closing = new OresScheduler(1); var open = new OresScheduler(1)) {
            closing.start(resume -> {
                owned.set(channel.readAsync());
                return OresScheduler.done(null);
            }).join();
            open.start(resume -> {
                survivor.set(channel.readAsync());
                return OresScheduler.done(null);
            }).join();
            assertEquals(before + 3, ChannelRuntime.activeArmRegistrationsForTesting());

            closing.close();

            assertRetired(owned.get());
            assertFalse(survivor.get().isDone());
            assertFalse(host.isDone());
            assertEquals(before + 2, ChannelRuntime.activeArmRegistrationsForTesting());
            channel.writeAsync(7).join();
            assertEquals(7, host.join());
        }
        assertRetired(survivor.get());
        assertEquals(before, ChannelRuntime.activeArmRegistrationsForTesting());
    }

    /** The turn is mid-flight when its scheduler closes, so the close sweep cannot see its read. */
    @Test
    void operationStartedAfterItsSchedulerClosedCancelsItself() throws Exception {
        int before = ChannelRuntime.activeArmRegistrationsForTesting();
        var channel = new ChannelRuntime.Channel<Integer>(0);
        var late = new java.util.concurrent.CompletableFuture<OresFuture<Integer>>();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var scheduler = new OresScheduler(1);
        scheduler.start(resume -> {
            entered.countDown();
            while (!scheduler.isClosed()) Thread.onSpinWait();
            late.complete(channel.readAsync());
            return OresScheduler.done(null);
        });
        entered.await();
        scheduler.close();
        assertRetired(late.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(before, ChannelRuntime.activeArmRegistrationsForTesting());
    }

    private static void assertRetired(OresFuture<?> future) {
        assertTrue(future.isDone());
        var failure = assertThrows(RuntimeException.class, future::join);
        assertTrue(OresFuture.unwrap(failure) instanceof CancellationException, failure.toString());
    }
}
