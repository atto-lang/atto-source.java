package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class AsyncGeneratorCarrierGuestTest {
    private static final String WORKERS = "ores.runtime.control.parallelism";

    private record Turn(String marker, Thread carrier, OresScheduler scheduler,
            Object domain, long dispatch) {}

    private static final class Capture extends OutputStream {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final List<Turn> turns = new ArrayList<>();
        private boolean producerParked;

        @Override
        public synchronized void write(int value) {
            if (value != '\n') {
                line.write(value);
                return;
            }
            String marker = line.toString(StandardCharsets.UTF_8).stripTrailing();
            line.reset();
            Turn turn = new Turn(marker, Thread.currentThread(), OresScheduler.current(),
                    OresScheduler.currentTaskDomain(), OresScheduler.currentDispatchId());
            if (marker.equals("consumer-progress") && turn.scheduler() != null) {
                producerParked = turn.scheduler().hasReleasedPendingAwaitForTest(turns.getFirst().domain());
            }
            turns.add(turn);
        }
    }

    @Test
    @Timeout(15)
    void yieldReleasesTheOnlyRootCarrierUntilTheNextGuestPull() throws Exception {
        String previous = System.setProperty(WORKERS, "1");
        Capture output = new Capture();
        try (var fixture = getClass().getResourceAsStream("/control-loop/async_generator.atto");
                Context context = Context.newBuilder(OresLanguage.ID)
                        .allowAllAccess(false).out(output).build()) {
            assertNotNull(fixture);
            String program = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
            context.eval(Source.newBuilder(OresLanguage.ID, program, "async_generator.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        } finally {
            if (previous == null) System.clearProperty(WORKERS);
            else System.setProperty(WORKERS, previous);
        }

        assertEquals(List.of("first-yield", "consumer-progress", "consumer-cooperated", "producer-resumed",
                "producer-cleanup", "result:19|23|true"),
                output.turns.stream().map(Turn::marker).toList());
        Turn first = output.turns.get(0);
        Turn consumer = output.turns.get(1);
        Turn cooperated = output.turns.get(2);
        Turn resumed = output.turns.get(3);
        Turn cleanup = output.turns.get(4);
        assertNotNull(first.scheduler());
        assertNotNull(first.domain());
        assertEquals(1, first.scheduler().parallelism());
        assertTrue(output.producerParked,
                "the generator must have returned its carrier while waiting for demand");
        assertSame(first.carrier(), consumer.carrier());
        assertSame(consumer.carrier(), cooperated.carrier());
        assertSame(consumer.domain(), cooperated.domain());
        assertNotSame(first.domain(), consumer.domain());
        assertSame(first.domain(), resumed.domain());
        assertSame(first.domain(), cleanup.domain());
        assertSame(first.carrier(), resumed.carrier());
        assertSame(first.carrier(), cleanup.carrier());
        assertTrue(first.dispatch() > 0);
        assertTrue(consumer.dispatch() > 0);
        assertTrue(cooperated.dispatch() > 0);
        assertTrue(resumed.dispatch() > 0);
        assertTrue(cleanup.dispatch() > 0);
        assertNotEquals(first.dispatch(), resumed.dispatch());
        assertNotEquals(consumer.dispatch(), cooperated.dispatch());
        assertNotEquals(resumed.dispatch(), cleanup.dispatch());
    }

    @Test
    @Timeout(15)
    void closePreservesAnOrdinaryDeferredFailureAfterPhysicalUnwind() throws Exception {
        Capture output = new Capture();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            String program = """
                    pub async gen* fail_during_close(): AsyncIterator<int> {
                      defer stdio.println("outer-cleanup");
                      try {
                        yield 1;
                      } finally {
                        await process.sleep_async(10);
                        rt fail("generator cleanup failed");
                      }
                      return;
                    }
                    pub async routine main(): void {
                      val stream = fail_during_close();
                      val first = await stream.next();
                      await stream.close();
                      return;
                    }
                    """;
            PolyglotException failure = assertThrows(PolyglotException.class, () ->
                    context.eval(Source.newBuilder(OresLanguage.ID, program, "generator_cleanup.atto")
                            .mimeType(OresLanguage.MIME_TYPE).build()));
            assertTrue(failure.getMessage().contains("generator cleanup failed"), failure::getMessage);
        }
        assertEquals(List.of("outer-cleanup"), output.turns.stream().map(Turn::marker).toList());
    }

}
