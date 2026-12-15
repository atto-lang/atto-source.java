package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

final class OresFutureWaiterCaptureRetirementTest {
    private static Object field(Object registration, String name) throws Exception {
        Field f = registration.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(registration);
    }
    private static void released(Object registration) throws Exception {
        assertNull(field(registration, "callback"));
        assertNull(field(registration, "epochCallback"));
    }

    @Test void detachedAndDeliveredRegistrationsReleaseCaptures() throws Exception {
        for (boolean epoch : new boolean[]{false,true}) {
            for (boolean detach : new boolean[]{false,true}) {
                for (boolean early : new boolean[]{false,true}) {
                    if (detach && early) continue;
                    OresFuture<Integer> f = new OresFuture<>();
                    AtomicInteger calls = new AtomicInteger();
                    if (early) assertTrue(f.completeFromRuntime(42));
                    var ticket = epoch
                        ? f.whenCompleteRuntimeCancellable(17, (e,v,x) -> {
                            assertEquals(17,e); assertEquals(42,v); assertNull(x); calls.incrementAndGet();
                        })
                        : f.whenCompleteRuntimeCancellable((v,x) -> {
                            assertEquals(42,v); assertNull(x); calls.incrementAndGet();
                        });
                    if (detach) assertTrue(ticket.detach());
                    if (!early) assertTrue(f.completeFromRuntime(42));
                    released(ticket);
                    assertFalse(ticket.detach());
                    assertEquals(detach?0:1,calls.get());
                }
            }
        }
    }

    @Test @Timeout(15) void losingDetachCannotRevokeInFlightCallback() throws Exception {
        OresFuture<Integer> f = new OresFuture<>();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        var ticket = f.whenCompleteRuntimeCancellable(17, (e,v,x) -> {
            entered.countDown();
            try {
                assertTrue(release.await(5,TimeUnit.SECONDS));
                assertEquals(17,e); assertEquals(42,v); assertNull(x);
                calls.incrementAndGet();
            } catch(Throwable failure) { error.set(failure); }
        });
        Thread worker = Thread.startVirtualThread(() -> f.completeFromRuntime(42));
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertFalse(ticket.detach());
            released(ticket);
        } finally {
            release.countDown();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
        assertNull(error.get()); assertEquals(1,calls.get());
    }
}
