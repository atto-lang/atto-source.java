package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mail that arrives while a turn is ending can start the next turn on another
 * lane before the first carrier has finished leaving. That hand-over must keep
 * turns apart without ending the actor.
 */
final class ActorTurnHandoverTest {
    @Test
    @Timeout(120)
    void mailThatArrivesAsATurnEndsNeverEndsTheActor() throws Exception {
        final int actors = 16;
        final int messages = 20_000;
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(), new ActorRuntime.DispatcherConfig(8, 8, 1))) {
            AtomicInteger overlaps = new AtomicInteger();
            AtomicReference<Throwable> trouble = new AtomicReference<>();
            List<Thread> senders = new ArrayList<>();
            List<AtomicLong> handled = new ArrayList<>();
            for (int a = 0; a < actors; a++) {
                AtomicLong seen = new AtomicLong();
                AtomicInteger inside = new AtomicInteger();
                handled.add(seen);
                ActorRuntime.ActorRef<Long> ref = runtime.spawn(() -> (context, message) -> {
                    if (inside.getAndIncrement() != 0) overlaps.incrementAndGet();
                    inside.decrementAndGet();
                    seen.incrementAndGet();
                });
                senders.add(Thread.ofPlatform().daemon(true).name("hand-over-sender-" + a).unstarted(() -> {
                    try {
                        for (long m = 1; m <= messages; m++) {
                            ref.send(m);
                            // Send the next one just as this turn is ending.
                            while (seen.get() < m) {
                                if (!ref.isAlive()) throw new IllegalStateException(
                                        "actor ended after " + seen.get(), ref.failure().orElse(null));
                                Thread.onSpinWait();
                            }
                        }
                    } catch (Throwable failure) {
                        trouble.compareAndSet(null, failure);
                    }
                }));
            }
            senders.forEach(Thread::start);
            for (Thread sender : senders) {
                sender.join(TimeUnit.SECONDS.toMillis(100));
                assertTrue(!sender.isAlive(), "every message was handled");
            }
            if (trouble.get() != null) throw new AssertionError(trouble.get());
            assertEquals(0, overlaps.get(), "turns of one actor never overlap");
            for (AtomicLong seen : handled) assertEquals(messages, seen.get());
        }
    }
}
