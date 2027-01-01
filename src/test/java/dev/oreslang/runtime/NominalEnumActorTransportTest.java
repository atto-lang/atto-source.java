package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
final class NominalEnumActorTransportTest {
    private static NominalEnumValue work(Object payload) {
        return new NominalEnumValue("app/jobs.atto", "Work", "Run", 2, payload);
    }

    @Test void exactImmutableGuestScalarRetainsIdentityAndChargesPayload() {
        for (Object payload : List.of(42L, 7, true, "value")) {
            var value = work(payload);
            assertSame(value, ActorRuntime.freeze(value));
            assertSame(value, ((List<?>) ActorRuntime.freeze(List.of(value))).getFirst());
            assertEquals(payload, value.payload());
        }
        assertTrue(work("x".repeat(1024)).transportLogicalBytes()
                > work("").transportLogicalBytes() + 2000);
        var local = work(42L);
        assertNotEquals(local, new NominalEnumValue("other/jobs.atto", "Work", "Run", 2, 42L));
        assertNotEquals(local, new NominalEnumValue("app/jobs.atto", "ForeignWork", "Run", 2, 42L));
        assertNotEquals(local, new NominalEnumValue("app/jobs.atto", "Work", "Run", 3, 42L));
    }

    @Test void unsupportedPayloadGraphsFailClosed() {
        for (Object payload : List.of(new ArrayList<>(List.of(1)), new Object(), java.util.Map.of("by", 1L),
                work(new Object()), record("list", new ArrayList<>(List.of(1))), record("nested", work(new Object())),
                new java.util.concurrent.atomic.AtomicLong(1))) {
            var value = work(payload);
            assertFalse(value.isPlainData());
            assertThrows(IllegalArgumentException.class, value::transportLogicalBytes);
            assertThrows(IllegalArgumentException.class, () -> ActorRuntime.freeze(value));
            assertThrows(IllegalArgumentException.class, () -> ActorRuntime.freeze(List.of(value)));
        }
    }

    private static PlainRecordValue record(String name, Object value) {
        return () -> java.util.Map.of(name, value);
    }

    @Test void recordsDoublesAndNestedEnumsArePlainData() {
        for (Object payload : List.of(1.5, work(1L), record("by", 1L), record("of", work(record("note", "x"))))) {
            var value = work(payload);
            assertSame(value, ActorRuntime.freeze(value));
            assertTrue(value.transportLogicalBytes() > work(null).transportLogicalBytes());
        }
    }

    /** Each layer holds the one below twice. A walk over all of it would take 2^60 steps. */
    @Test void layersThatShareAPartAreReadOnce() {
        var value = work(1L);
        for (int i = 0; i < 70; i++) {
            NominalEnumValue below = value;
            value = work((PlainRecordValue) () -> java.util.Map.of("a", below, "b", below));
        }
        assertTrue(value.isPlainData());
        // The size is that of a full copy, so no mailbox takes it. It must not overflow into a small one.
        assertEquals(Long.MAX_VALUE, value.transportLogicalBytes());
    }

    @Test void anActorRefInAnEnumIsCheckedLikeAnActorRef() throws Exception {
        var received = new CountDownLatch(2);
        try (var runtime = new ActorRuntime(); var other = new ActorRuntime()) {
            var own = runtime.<Object>spawnPrivate(() -> (value, context) -> received.countDown());
            var shared = runtime.<Object>spawnShared(() -> (value, context) -> received.countDown());
            var foreign = other.<Object>spawnPrivate(() -> (value, context) -> {});
            for (var actor : List.of(own, shared, foreign)) actor.ready().get(5, TimeUnit.SECONDS);
            for (var target : List.of(own, shared)) {
                target.send(work(record("to", work(own))));
                for (Object bad : List.of(work(foreign), work(record("to", work(foreign))),
                        List.of(work(foreign)))) {
                    assertThrows(IllegalArgumentException.class, () -> target.send(bad));
                }
            }
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class, () -> ActorRuntime.freeze(work(own)));
        }
    }

    @Test void trustedPrivateAndSharedMailboxCarryActualGuestEnumRepresentation() throws Exception {
        var expected = work(42L);
        var received = new CountDownLatch(2);
        var failure = new AtomicReference<Throwable>();
        try (var runtime = new ActorRuntime()) {
            var privateActor = runtime.<Object>spawnPrivate(() -> (value, context) -> {
                try { assertSame(expected, value); }
                catch (Throwable error) { failure.compareAndSet(null, error); }
                finally { received.countDown(); }
            });
            var sharedActor = runtime.<Object>spawnShared(() -> (value, context) -> {
                try { assertSame(expected, value); }
                catch (Throwable error) { failure.compareAndSet(null, error); }
                finally { received.countDown(); }
            });
            privateActor.ready().get(5, TimeUnit.SECONDS);
            sharedActor.ready().get(5, TimeUnit.SECONDS);
            privateActor.send(expected);
            sharedActor.send(expected);
            assertTrue(received.await(5, TimeUnit.SECONDS));
            if (failure.get() != null) throw new AssertionError(failure.get());
            privateActor.stop();
            sharedActor.stop();
            assertTrue(privateActor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(sharedActor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void untrustedIngressDeniesDirectAndNestedGuestEnums() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var actor = runtime.<Object>spawnUntrusted(context -> (value, turn) -> {});
            actor.ready().get(5, TimeUnit.SECONDS);
            assertThrows(SecurityException.class, () -> actor.send(work(42L)));
            assertThrows(SecurityException.class, () -> actor.send(List.of(work(42L))));
            actor.send("ordinary-data");
            actor.stop();
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
