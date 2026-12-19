package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Host+ActorRuntime route proof; source guest and socket integration remain separate gates. */
@Timeout(20)
final class ActorRollingGenerationRouteTest {
    @Test void alreadyAdmittedOldPhysicalActorCompletesWhileNewOneServes() throws Exception {
        CountDownLatch oldEntered = new CountDownLatch(1);
        OresFuture<Void> finishOld = new OresFuture<>();
        CountDownLatch oldCompleted = new CountDownLatch(1);
        CountDownLatch newCompleted = new CountDownLatch(1);
        try (var runtime = new ActorRuntime()) {
            // Use transport-supported immutable messages, not raw Java arrays.
            // Model a suspended logical receive without parking a shared carrier.
            var oldActor = runtime.<String>spawnShared(() -> (payload, context) -> {
                if ("hold".equals(payload)) {
                    context.runtime().suspendCurrentUserMailboxUntil(finishOld);
                    oldEntered.countDown();
                } else if ("after".equals(payload)) {
                    oldCompleted.countDown();
                } else {
                    fail("unexpected old-generation payload: " + payload);
                }
            });
            var newActor = runtime.<String>spawnShared(() -> (payload, context) -> {
                assertEquals("new", payload);
                newCompleted.countDown();
            });
            try {
                oldActor.getReady().get(5, TimeUnit.SECONDS);
                newActor.getReady().get(5, TimeUnit.SECONDS);
                try (var route = new ActorRollingGenerationRoute<>(11L, oldActor, 2);
                     var acceptedOld = route.acquire()) {
                    acceptedOld.target().send("hold");
                    assertTrue(oldEntered.await(5, TimeUnit.SECONDS));
                    acceptedOld.target().send("after");
                    assertTrue(route.publishReady(1L, newActor));
                    assertFalse(route.admissionsDrained(1L));
                    try (var acceptedNew = route.acquire()) {
                        assertEquals(2, acceptedNew.epoch());
                        assertSame(newActor, acceptedNew.target());
                        acceptedNew.target().send("new");
                        assertTrue(newCompleted.await(5, TimeUnit.SECONDS),
                                "new actor cannot depend on old completion");
                    }
                    assertEquals(1L, oldCompleted.getCount(),
                            "queued old work must not overtake the suspended logical receive");
                    assertEquals(2, route.snapshot().liveGenerations());
                    assertTrue(finishOld.completeFromRuntime(null));
                    assertTrue(oldCompleted.await(5, TimeUnit.SECONDS));
                    oldActor.stop();
                    oldActor.getDone().get(5, TimeUnit.SECONDS);
                    acceptedOld.close();
                    assertTrue(route.admissionsDrained(1L));
                    assertThrows(IllegalStateException.class,
                            () -> route.acknowledgePhysicallyRetired(1L),
                            "traffic and actor terminal state do not prove physical quiescence");
                    assertEquals(2, route.snapshot().liveGenerations());
                    newActor.stop();
                    newActor.getDone().get(5, TimeUnit.SECONDS);
                }
            } finally {
                finishOld.completeFromRuntime(null);
            }
        }
    }

    @Test void staleEpochAndFailedCandidateNeverChangeServingRoute() {
        Object old = new Object(); Object next = new Object();
        try (var route = new ActorRollingGenerationRoute<>(1L, old, 2)) {
            assertThrows(NullPointerException.class, () -> route.publishReady(1L, null));
            assertThrows(IllegalArgumentException.class, () -> route.publishReady(1L, old));
            assertFalse(route.publishReady(0L, next));
            assertEquals(1L, route.snapshot().activeEpoch());
            try (var ref = route.acquire()) { assertSame(old, ref.target()); }
            assertTrue(route.publishReady(1L, next));
            assertFalse(route.publishReady(1L, new Object()));
            assertThrows(IllegalArgumentException.class,
                    () -> route.publishReady(2L, old),
                    "cannot resurrect a retained draining physical actor");
            assertEquals(2L, route.snapshot().activeEpoch());
        }
    }

    @Test void boundedRetainedGenerationsFailClosedWithoutPrematureReclamation() {
        Object old = new Object(); Object second = new Object();
        try (var route = new ActorRollingGenerationRoute<>(8L, old, 2)) {
            var held = route.acquire();
            assertTrue(route.publishReady(1L, second));
            assertThrows(IllegalStateException.class,
                    () -> route.acknowledgePhysicallyRetired(1L));
            assertThrows(IllegalStateException.class,
                    () -> route.publishReady(2L, new Object()));
            assertEquals(2L, route.snapshot().activeEpoch());
            held.close();
            assertThrows(IllegalStateException.class, held::target);
            assertTrue(route.admissionsDrained(1L));
            assertThrows(IllegalStateException.class,
                    () -> route.acknowledgePhysicallyRetired(1L));
            assertEquals(2, route.snapshot().liveGenerations());
            assertThrows(IllegalStateException.class,
                    () -> route.publishReady(2L, new Object()),
                    "safe boundedness beats unverified physical release");
            assertEquals(2L, route.snapshot().activeEpoch());
        }
    }

    @Test void concurrentPromotionsAreLinearizedWithoutABA() throws Exception {
        try (var route = new ActorRollingGenerationRoute<>(9L, new Object(), 4)) {
            int threads = 12;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicInteger won = new AtomicInteger();
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            for (int i = 0; i < threads; i++) {
                Thread worker = Thread.ofPlatform().start(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) return;
                        if (route.publishReady(1L, new Object())) won.incrementAndGet();
                    } catch (Throwable failure) {
                        unexpected.compareAndSet(null, failure);
                    } finally { done.countDown(); }
                });
                worker.setName("config-promotion-race");
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(unexpected.get(), "concurrent publication must not throw");
            assertEquals(1, won.get());
            assertEquals(2L, route.snapshot().activeEpoch());
        }
    }

    @Test void shutdownClosesAdmissionButRetainsExistingLeases() {
        var route = new ActorRollingGenerationRoute<>(10L, new Object(), 2);
        var ref = route.acquire();
        route.close();
        route.close();
        assertFalse(route.admissionsDrained(1L));
        assertThrows(IllegalStateException.class, route::acquire);
        assertThrows(IllegalStateException.class,
                () -> route.publishReady(1L, new Object()));
        assertThrows(IllegalStateException.class,
                () -> route.acknowledgePhysicallyRetired(1L));
        ref.close(); ref.close();
        assertTrue(route.admissionsDrained(1L));
        assertThrows(IllegalStateException.class,
                () -> route.acknowledgePhysicallyRetired(1L),
                "shutdown never manufactures physical retirement proof");
    }
}
