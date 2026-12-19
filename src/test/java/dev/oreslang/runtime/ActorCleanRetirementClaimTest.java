package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorCleanRetirementClaimTest {
    @Test
    void successfulRetirementIsBoundToExactHandleAndClaimedOnce() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             ActorRuntime other = new ActorRuntime()) {
            var ref = runtime.<Integer>spawn(() -> (message, context) -> {});
            var sibling = runtime.<Integer>spawn(() -> (message, context) -> {});
            var foreign = other.<Integer>spawn(() -> (message, context) -> {});
            ref.getReady().get(5, TimeUnit.SECONDS);
            assertFalse(ref.tryClaimCleanRetirement(ref.address()));
            ref.stop();
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertFalse(ref.tryClaimCleanRetirement(sibling.address()));
            assertFalse(ref.tryClaimCleanRetirement(foreign.address()));
            var address = ref.address();
            assertFalse(ref.tryClaimCleanRetirement(new ActorRuntime.ActorAddress(
                    address.runtimeId(), address.actorId(), address.generation() + 1,
                    address.kind(), address.transport())));
            try (var pool = Executors.newFixedThreadPool(2)) {
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return ref.tryClaimCleanRetirement(address); });
                var b = pool.submit(() -> { start.await(); return ref.tryClaimCleanRetirement(address); });
                start.countDown();
                assertNotEquals(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            }
            assertFalse(ref.tryClaimCleanRetirement(address));
        }
    }

    @Test
    void cleanupFailureCannotAuthorizeRelease() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            runtime.setActorExitHook(domain -> { throw new IllegalStateException("synthetic exit cleanup failure"); });
            var ref = runtime.<Integer>spawn(() -> (message, context) -> {});
            ref.getReady().get(5, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(ref.failure().isPresent());
            assertFalse(ref.tryClaimCleanRetirement(ref.address()));
        }
    }

    @Test
    void actorCodeCannotClaimHostRetirement() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var retired = runtime.<Integer>spawn(() -> (message, context) -> {});
            retired.getReady().get(5, TimeUnit.SECONDS);
            retired.stop();
            assertTrue(retired.awaitTermination(5, TimeUnit.SECONDS));
            var denied = new java.util.concurrent.CompletableFuture<Boolean>();
            var observer = runtime.<Integer>spawn(() -> (message, context) -> {
                try {
                    retired.tryClaimCleanRetirement(retired.address());
                    denied.complete(false);
                } catch (SecurityException expected) {
                    denied.complete(true);
                }
            });
            observer.send(1);
            assertTrue(denied.get(5, TimeUnit.SECONDS));
            assertTrue(retired.tryClaimCleanRetirement(retired.address()));
        }
    }

    @Test
    void hostClaimWaitsForCleanupAndCannotBeReplayed() throws Exception {
        exerciseBlockedExit(false);
    }

    @Test
    void failedCleanupNeverPublishesClaimEvenAfterBarrier() throws Exception {
        exerciseBlockedExit(true);
    }

    private static void exerciseBlockedExit(boolean failCleanup) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (ActorRuntime runtime = new ActorRuntime()) {
            runtime.setActorExitHook(domain -> {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test cleanup release timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                if (failCleanup) throw new IllegalStateException("injected cleanup failure");
            });
            var ref = runtime.<Integer>spawn(() -> (message, context) -> {});
            ref.getReady().get(5, TimeUnit.SECONDS);
            var address = ref.address();
            var stale = new ActorRuntime.ActorAddress(address.runtimeId(), address.actorId(),
                    address.generation() + 1, address.kind(), address.transport());
            try (var pool = Executors.newFixedThreadPool(4)) {
                try {
                    var stopping = pool.submit(() -> ref.stop());
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    assertFalse(ref.awaitTermination(0, TimeUnit.NANOSECONDS));
                    var early = pool.submit(() -> ref.tryClaimCleanRetirement(address));
                    var wrong = pool.submit(() -> ref.tryClaimCleanRetirement(stale));
                    assertFalse(early.get(5, TimeUnit.SECONDS));
                    assertFalse(wrong.get(5, TimeUnit.SECONDS));
                    release.countDown();
                    stopping.get(5, TimeUnit.SECONDS);
                    assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
                    assertFalse(ref.tryClaimCleanRetirement(stale));

                    var start = new CountDownLatch(1);
                    var first = pool.submit(() -> { start.await(); return ref.tryClaimCleanRetirement(address); });
                    var second = pool.submit(() -> { start.await(); return ref.tryClaimCleanRetirement(address); });
                    start.countDown();
                    int winners = (first.get(5, TimeUnit.SECONDS) ? 1 : 0)
                            + (second.get(5, TimeUnit.SECONDS) ? 1 : 0);
                    assertEquals(failCleanup ? 0 : 1, winners);
                    assertFalse(ref.tryClaimCleanRetirement(address));
                    if (failCleanup) assertTrue(ref.failure().isPresent());
                } finally {
                    release.countDown();
                }
            }
        }
    }
}
