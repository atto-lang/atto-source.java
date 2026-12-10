package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Real ActorRuntime dispatch and termination tests. Native/FFI physical
 * verification is deliberately NOT implied by the Java done() barrier.
 */
@Timeout(25)
final class SupervisorEscrowSubtreeRecoveryIntegrationTest {
    private static final AtomicReference<CountDownLatch> SIBLING_PROGRESS =
            new AtomicReference<>();

    @Test
    void failedSupervisorAutomaticallyCancelsNestedPolicyChildrenButNotSibling()
            throws Exception {
        CountDownLatch siblingSignal = new CountDownLatch(1);
        SIBLING_PROGRESS.set(siblingSignal);
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ignored -> false);
            ActorRuntime.ActorRef<String> supervisor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        if ("panic".equals(message)) throw new IllegalStateException("policy crash");
                    });
            ActorRuntime.ActorRef<String> childSupervisor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> leaf = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> sibling = runtime.spawnPrivate(
                    ignored -> (message, turn) -> SIBLING_PROGRESS.get().countDown());

            long root = recovery.attach(supervisor, null);
            recovery.attach(childSupervisor, supervisor);
            recovery.attach(leaf, childSupervisor);
            recovery.attach(sibling, null);

            supervisor.getReady().get(5, TimeUnit.SECONDS);
            childSupervisor.getReady().get(5, TimeUnit.SECONDS);
            leaf.getReady().get(5, TimeUnit.SECONDS);
            sibling.getReady().get(5, TimeUnit.SECONDS);
            supervisor.send("panic");

            assertThrows(ExecutionException.class,
                    () -> supervisor.done().get(5, TimeUnit.SECONDS));
            assertTrue(childSupervisor.awaitTermination(5, TimeUnit.SECONDS),
                    "nested supervisor should be cancelled automatically");
            assertTrue(leaf.awaitTermination(5, TimeUnit.SECONDS),
                    "nested leaf should be cancelled automatically");
            assertNull(recovery.controlFault(), "CONTROL scheduler must remain healthy");
            assertEquals(1, bridge.pendingCount(), "failed supervisor notice is retained");
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.PENDING_FAILURE,
                    recovery.restartBlocker(root));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(root));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(root), () -> { }));
            assertEquals(
                    SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.PHYSICAL_RELEASE_UNVERIFIED,
                    recovery.restartBlocker(root),
                    "a Java actor done barrier cannot forge native/FFI release");

            sibling.send("still-running");
            assertTrue(siblingSignal.await(5, TimeUnit.SECONDS));
            assertTrue(sibling.isAlive());
        } finally {
            SIBLING_PROGRESS.compareAndSet(siblingSignal, null);
        }
    }

    @Test
    void testOnlyPhysicalOraclePermitsNewGenerationAndRejectsReplayedPermit()
            throws Exception {
        // This synthetic TRUE verifier is deliberately test-only. Production
        // integration must use an authenticated native/FFI release receipt.
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        if ("fail".equals(message)) throw new IllegalStateException("first");
                    });
            long oldNode = recovery.attach(first, null);
            first.send("fail");
            assertThrows(ExecutionException.class,
                    () -> first.done().get(5, TimeUnit.SECONDS));
            assertEquals(1, bridge.pendingCount());
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(oldNode), () -> { }));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.READY,
                    recovery.restartBlocker(oldNode));

            var permit = recovery.reserveRestart(oldNode);
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(oldNode));
            ActorRuntime.ActorRef<String> replacement = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long replacementNode = recovery.attachReplacement(permit, replacement, null);
            assertTrue(replacement.generation() > first.generation());
            assertTrue(replacementNode != oldNode);
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.ALREADY_REPLACED,
                    recovery.restartBlocker(oldNode));
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(permit, replacement, null));
            assertFalse(first.isAlive(), "old generation must stay stopped");
            replacement.send("healthy");
            replacement.getReady().get(5, TimeUnit.SECONDS);
            assertTrue(replacement.isAlive());
            assertEquals(replacement.generation(),
                    bridge.snapshot().get(replacementNode).generation());
        }
    }

    @Test
    void testOnlyPhysicalOracleRebuildsNestedTreeTopDown()
            throws Exception {
        // The verifier is synthetic: proves epoch mechanics, NOT FFI cleanup.
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            ActorRuntime.ActorRef<String> oldS = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        if ("crash".equals(message)) throw new IllegalStateException("S");
                    });
            ActorRuntime.ActorRef<String> oldT = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> oldA = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long oldSId = recovery.attach(oldS, null);
            long oldTId = recovery.attach(oldT, oldS);
            long oldAId = recovery.attach(oldA, oldT);
            oldS.getReady().get(5, TimeUnit.SECONDS);
            oldT.getReady().get(5, TimeUnit.SECONDS);
            oldA.getReady().get(5, TimeUnit.SECONDS);
            oldS.send("crash");
            assertThrows(ExecutionException.class,
                    () -> oldS.done().get(5, TimeUnit.SECONDS));
            assertTrue(oldT.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(oldA.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(oldSId), () -> { }));

            ActorRuntime.ActorRef<String> newS = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long newSId = recovery.attachReplacement(
                    recovery.reserveRestart(oldSId), newS, null);
            assertNotEquals(oldSId, newSId);
            ActorRuntime.ActorRef<String> newT = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var childPermit = recovery.reserveRestart(oldTId);
            // A wrong-parent attempt must neither create a successor nor
            // consume the exact permit owned by the legitimate parent.
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(childPermit, newT, null));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.READY,
                    recovery.restartBlocker(oldTId));
            assertThrows(IllegalStateException.class,
                    () -> recovery.reserveRestart(oldTId),
                    "denied misparented attempt must leave the existing reservation intact");
            long newTId = recovery.attachReplacement(childPermit, newT, newS);
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(childPermit, newT, newS));
            assertNotEquals(oldTId, newTId);
            ActorRuntime.ActorRef<String> newA = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long newAId = recovery.attachReplacement(
                    recovery.reserveRestart(oldAId), newA, newT);
            assertNotEquals(oldAId, newAId);
            assertTrue(newS.generation() > oldS.generation());
            assertTrue(newT.generation() > oldT.generation());
            assertTrue(newA.generation() > oldA.generation());
            assertEquals(newSId, bridge.snapshot().get(newTId).parentId());
            assertEquals(newTId, bridge.snapshot().get(newAId).parentId());
            newS.getReady().get(5, TimeUnit.SECONDS);
            newT.getReady().get(5, TimeUnit.SECONDS);
            newA.getReady().get(5, TimeUnit.SECONDS);
            newA.send("hello");
            assertTrue(newA.isAlive());
            assertFalse(oldA.isAlive());
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.ALREADY_REPLACED,
                    recovery.restartBlocker(oldAId));
        }
    }

    @Test
    void concurrentHostAttachAndSupervisorCrashNeverLeaveAnUntrackedControlNode()
            throws Exception {
        for (int round = 0; round < 8; round++) {
            try (ActorRuntime runtime = new ActorRuntime();
                 var control = Executors.newSingleThreadExecutor();
                 var racers = Executors.newFixedThreadPool(2)) {
                var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
                var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                        runtime, bridge, control, ignored -> false);
                ActorRuntime.ActorRef<String> supervisor = runtime.spawnPrivate(
                        ignored -> (message, turn) -> {
                            if ("crash".equals(message)) {
                                throw new IllegalStateException("injected supervisor crash");
                            }
                        });
                ActorRuntime.ActorRef<String> child = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                recovery.attach(supervisor, null);
                supervisor.getReady().get(5, TimeUnit.SECONDS);
                var start = new CountDownLatch(1);
                Future<Long> joining = racers.submit(() -> {
                    start.await();
                    return recovery.attach(child, supervisor);
                });
                Future<?> crashing = racers.submit(() -> {
                    start.await();
                    supervisor.send("crash");
                    return null;
                });
                start.countDown();
                crashing.get(5, TimeUnit.SECONDS);
                long attached = -1L;
                try {
                    attached = joining.get(5, TimeUnit.SECONDS);
                } catch (ExecutionException rejected) {
                    assertInstanceOf(IllegalStateException.class, rejected.getCause(),
                            "only a fenced supervisor may reject host child attachment");
                }
                assertThrows(ExecutionException.class,
                        () -> supervisor.done().get(5, TimeUnit.SECONDS));
                if (attached > 0) {
                    assertTrue(child.awaitTermination(5, TimeUnit.SECONDS),
                            "a published CONTROL child must be retired after supervisor failure");
                    assertNotNull(bridge.snapshot().get(attached));
                    assertEquals(3, bridge.snapshot().size());
                } else {
                    assertEquals(2, bridge.snapshot().size(),
                            "rejected attachment must not strand a CONTROL ledger entry");
                    runtime.cancel(child);
                    assertTrue(child.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(1, bridge.pendingCount());
                assertNull(recovery.controlFault(),
                        "coordinator must not observe a ledger node without an ActorRef");
            }
        }
    }

    @Test
    void inlineControlExecutorFailsClosedInsteadOfRunningUnderActorLock()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, Runnable::run, ignored -> false);
            ActorRuntime.ActorRef<String> supervisor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        if ("fail".equals(message)) throw new IllegalStateException("fault");
                    });
            ActorRuntime.ActorRef<String> child = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long id = recovery.attach(supervisor, null);
            recovery.attach(child, supervisor);
            supervisor.send("fail");
            assertThrows(ExecutionException.class,
                    () -> supervisor.done().get(5, TimeUnit.SECONDS));
            assertNotNull(recovery.controlFault(),
                    "inline host callback must poison CONTROL authority");
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.CONTROL_FAILED,
                    recovery.restartBlocker(id));
            assertEquals(1, bridge.pendingCount());
        }
    }

    @Test
    void rootRecoveryUsesOneBudgetAcrossSuccessorsAndEnforcesBackoffAtAttach()
            throws Exception {
        // Synthetic physical verifier, not native/FFI release certification.
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE - 50);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("first failed");
                    });
            long firstNode = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 100, 100, 0),
                    clock::get);
            first.send("fail");
            assertThrows(ExecutionException.class,
                    () -> first.done().get(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(firstNode));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(firstNode), () -> { }));
            var permit = recovery.reserveRestart(firstNode);
            assertEquals(100L, recovery.restartDelayRemainingNanos(permit));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(firstNode));

            ActorRuntime.ActorRef<String> next = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("replacement failed");
                    });
            clock.addAndGet(99);
            assertEquals(1L, recovery.restartDelayRemainingNanos(permit));
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(permit, next, null));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(firstNode));
            clock.incrementAndGet();
            assertEquals(0L, recovery.restartDelayRemainingNanos(permit));
            long nextNode = recovery.attachReplacement(permit, next, null);
            assertNotEquals(firstNode, nextNode);
            assertThrows(IllegalStateException.class,
                    () -> recovery.restartDelayRemainingNanos(permit));
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(permit, next, null));
            next.send("fail again");
            assertThrows(ExecutionException.class,
                    () -> next.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nextNode), () -> { }));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nextNode));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.RESTART_ESCALATED,
                    recovery.restartBlocker(nextNode));
            clock.addAndGet(2_000);
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nextNode));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.RESTART_ESCALATED,
                    recovery.restartBlocker(nextNode));
        }
    }


    @Test
    void cohortSharesBudgetAndEscalationInvalidatesOtherPendingPermit()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(1);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("first");
                    });
            ActorRuntime.ActorRef<String> second = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("second");
                    });
            var config = new ActorSupervisorRestartCircuit.Config(2, 1, 1_000, 100, 100, 0);
            assertThrows(IllegalArgumentException.class,
                    () -> recovery.attachRestartManagedRoots(java.util.List.of(first, first),
                            config, clock::get));
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(first, second),
                    config, clock::get);
            first.send("fail");
            assertThrows(ExecutionException.class,
                    () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            var permit = recovery.reserveRestart(nodes.get(0));
            assertEquals(100L, recovery.restartDelayRemainingNanos(permit));
            assertTrue(second.isAlive(), "one-for-one must leave its sibling running");

            second.send("fail");
            assertThrows(ExecutionException.class,
                    () -> second.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(1)), () -> { }));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(1)));
            for (long node : nodes) {
                assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.RESTART_ESCALATED,
                        recovery.restartBlocker(node));
            }
            clock.addAndGet(2_000);
            assertThrows(IllegalStateException.class,
                    () -> recovery.restartDelayRemainingNanos(permit));
            ActorRuntime.ActorRef<String> replacement = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            assertThrows(IllegalStateException.class,
                    () -> recovery.attachReplacement(permit, replacement, null));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(1)));
            assertNull(recovery.controlFault(), "policy escalation is not an executor fault");
        }
    }

    @Test
    void cohortBudgetPersistsAfterSuccessfulReplacementAcrossDifferentSlots()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(10);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("first");
                    });
            ActorRuntime.ActorRef<String> second = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("second");
                    });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(first, second),
                    new ActorSupervisorRestartCircuit.Config(2, 1, 1_000, 0, 0, 0), clock::get);
            first.send("fail");
            assertThrows(ExecutionException.class,
                    () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            var permit = recovery.reserveRestart(nodes.get(0));
            ActorRuntime.ActorRef<String> replacement = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            long successor = recovery.attachReplacement(permit, replacement, null);
            replacement.getReady().get(5, TimeUnit.SECONDS);
            assertTrue(replacement.isAlive());

            second.send("fail");
            assertThrows(ExecutionException.class,
                    () -> second.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(1)), () -> { }));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(1)));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.RESTART_ESCALATED,
                    recovery.restartBlocker(successor));
            assertTrue(replacement.isAlive(),
                    "escalation closes admission; parent-driven retirement is separate");
        }
    }


    @Test
    void restartWakeupIsSingleFlightCancellableAndDoesNotConsumePermit()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor(
                     r -> new Thread(r, "restart-test-control"));
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(1);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("failure");
                    });
            long node = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 100, 100, 0),
                    clock::get);
            first.send("fail");
            assertThrows(ExecutionException.class,
                    () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(node), () -> { }));
            var permit = recovery.reserveRestart(node);
            var gate = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            timer.execute(() -> {
                entered.countDown();
                try {
                    if (!gate.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("timer gate timed out");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var cancelled = recovery.scheduleRestartWakeup(permit, timer);
                assertThrows(IllegalStateException.class,
                        () -> recovery.scheduleRestartWakeup(permit, timer));
                assertTrue(recovery.cancelRestartWakeup(cancelled));
                assertFalse(recovery.cancelRestartWakeup(cancelled));
                assertTrue(cancelled.completion().toCompletableFuture().isCompletedExceptionally());

                // Inject a scheduler which rejects submissions. Rejection must
                // remove its wakeup reservation and leave the permit reusable.
                try (var rejected = Executors.newSingleThreadScheduledExecutor()) {
                    rejected.shutdown();
                    assertThrows(java.util.concurrent.RejectedExecutionException.class,
                            () -> recovery.scheduleRestartWakeup(permit, rejected));
                }
                clock.addAndGet(100);
                var valid = recovery.scheduleRestartWakeup(permit, timer);
                var observedThread = new AtomicReference<String>();
                var observed = valid.completion().thenRun(() ->
                        observedThread.set(Thread.currentThread().getName()));
                ActorRuntime.ActorRef<String> replacement = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                assertThrows(IllegalStateException.class,
                        () -> recovery.attachReplacement(permit, replacement, null));
                gate.countDown();
                observed.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals("restart-test-control", observedThread.get());
                assertFalse(recovery.cancelRestartWakeup(valid));
                long successor = recovery.attachReplacement(permit, replacement, null);
                assertNotEquals(node, successor);
                assertThrows(IllegalStateException.class,
                        () -> recovery.scheduleRestartWakeup(permit, timer));
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void queuedRestartWakeupRevalidatesCohortEscalationBeforeNotification()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(1);
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("a"); });
            ActorRuntime.ActorRef<String> b = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("b"); });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(a, b),
                    new ActorSupervisorRestartCircuit.Config(2, 1, 1_000, 0, 0, 0), clock::get);
            a.send("fail");
            assertThrows(ExecutionException.class, () -> a.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            var permit = recovery.reserveRestart(nodes.get(0));
            var gate = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            timer.execute(() -> {
                entered.countDown();
                try {
                    if (!gate.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("timer gate timed out");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var wakeup = recovery.scheduleRestartWakeup(permit, timer);
                b.send("fail");
                assertThrows(ExecutionException.class, () -> b.done().get(5, TimeUnit.SECONDS));
                assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(1)), () -> { }));
                assertThrows(IllegalStateException.class,
                        () -> recovery.reserveRestart(nodes.get(1)));
                gate.countDown();
                var denied = assertThrows(ExecutionException.class,
                        () -> wakeup.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, denied.getCause());
                assertFalse(recovery.cancelRestartWakeup(wakeup));
                assertThrows(IllegalStateException.class,
                        () -> recovery.scheduleRestartWakeup(permit, timer));
            } finally {
                gate.countDown();
            }
        }
    }


    @Test
    void automaticReplacementClaimsPermitAndActivatesExactlyOneNewGeneration()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            var clock = new java.util.concurrent.atomic.AtomicLong(1);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("fail"); });
            long node = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 100, 100, 0),
                    clock::get);
            first.send("fail");
            assertThrows(ExecutionException.class, () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(node), () -> { }));
            var permit = recovery.reserveRestart(node);
            var entered = new CountDownLatch(1);
            var gate = new CountDownLatch(1);
            timer.execute(() -> {
                entered.countDown();
                try {
                    if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("timer gate");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var cancelled = recovery.<String>scheduleRestartReplacement(
                        permit, timer, context -> (message, turn) -> { });
                assertThrows(IllegalStateException.class, () ->
                        recovery.<String>scheduleRestartReplacement(
                                permit, timer, context -> (message, turn) -> { }));
                assertTrue(recovery.cancelRestartJob(cancelled));
                assertFalse(recovery.cancelRestartJob(cancelled));
                assertTrue(cancelled.completion().toCompletableFuture().isCompletedExceptionally());
                assertEquals(2, bridge.snapshot().size(), "cancel must not allocate a successor");
                clock.addAndGet(100);
                var job = recovery.<String>scheduleRestartReplacement(
                        permit, timer, context -> (message, turn) -> { });
                assertThrows(IllegalStateException.class,
                        () -> recovery.scheduleRestartWakeup(permit, timer));
                ActorRuntime.ActorRef<String> competing = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                try {
                    assertThrows(IllegalStateException.class,
                            () -> recovery.attachReplacement(permit, competing, null));
                } finally {
                    runtime.cancel(competing);
                }
                gate.countDown();
                var replacement = job.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                replacement.getReady().get(5, TimeUnit.SECONDS);
                assertTrue(replacement.isAlive());
                assertTrue(replacement.generation() > first.generation());
                assertEquals(3, bridge.snapshot().size());
                assertNotEquals(node, bridge.nodeId(replacement));
                assertFalse(recovery.cancelRestartJob(job));
                assertThrows(IllegalStateException.class, () ->
                        recovery.<String>scheduleRestartReplacement(
                                permit, timer, context -> (message, turn) -> { }));
                assertNull(recovery.controlFault());
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void automaticReplacementRechecksPhysicalReleaseBeforeCreatingActor()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var physical = new java.util.concurrent.atomic.AtomicBoolean(true);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> physical.get());
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("fail"); });
            long node = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 0, 0, 0), () -> 1L);
            first.send("fail");
            assertThrows(ExecutionException.class, () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(node), () -> { }));
            var permit = recovery.reserveRestart(node);
            physical.set(false);
            var denied = recovery.<String>scheduleRestartReplacement(
                    permit, timer, context -> (message, turn) -> { });
            var failure = assertThrows(ExecutionException.class,
                    () -> denied.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(2, bridge.snapshot().size());
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.PHYSICAL_RELEASE_UNVERIFIED,
                    recovery.restartBlocker(node));
            assertFalse(recovery.cancelRestartJob(denied));
            physical.set(true);
            var retry = recovery.<String>scheduleRestartReplacement(
                    permit, timer, context -> (message, turn) -> { });
            var replacement = retry.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            replacement.getReady().get(5, TimeUnit.SECONDS);
            assertEquals(3, bridge.snapshot().size());
            assertTrue(replacement.isAlive());
            assertNull(recovery.controlFault());
        }
    }


    @Test
    void hostOneForAllRetiresWholeCohortWithoutGrantingReplacement() throws Exception {
        exerciseRetirementOnly(ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL);
    }

    @Test
    void hostRestForOneRetiresSuffixAndLeavesEarlierSiblingRunning() throws Exception {
        exerciseRetirementOnly(ActorSupervisorRestartCircuit.Strategy.REST_FOR_ONE);
    }

    private void exerciseRetirementOnly(ActorSupervisorRestartCircuit.Strategy strategy)
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var release = new java.util.concurrent.atomic.AtomicBoolean(false);
            var verifierCalls = new java.util.concurrent.atomic.AtomicInteger();
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> {
                        verifierCalls.incrementAndGet();
                        return release.get();
                    });
            ActorRuntime.ActorRef<String> earlier = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> anchor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("cohort anchor");
                    });
            ActorRuntime.ActorRef<String> later = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> descendant = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var nodes = recovery.attachRestartManagedRoots(
                    java.util.List.of(earlier, anchor, later),
                    new ActorSupervisorRestartCircuit.Config(3, 8, 1000, 0, 0, 0));
            long child = recovery.attach(descendant, later);
            for (var ref : java.util.List.of(earlier, anchor, later, descendant))
                ref.getReady().get(5, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class,
                    () -> recovery.retireRestartManagedCohort(nodes.get(1), strategy));
            assertTrue(bridge.mayAdmitFromRuntime(nodes.get(0), earlier.generation()));
            assertTrue(bridge.mayAdmitFromRuntime(nodes.get(2), later.generation()));
            int actorsBeforeInvalidControl = runtime.actorCount();
            var liveControl = new SupervisorFailureEscrowV1.RestartMember(nodes.get(0), earlier.generation());
            assertThrows(IllegalStateException.class, () -> runtime.reserveDormantRestartCohort(
                    1, new long[]{earlier.generation()}, java.util.List.of(dormantFactory()),
                    bridge, new SupervisorFailureEscrowV1.RestartMember[]{liveControl}));
            assertEquals(actorsBeforeInvalidControl, runtime.actorCount(),
                    "invalid CONTROL predecessor must roll back dormant actor allocation");

            anchor.send("fail");
            assertThrows(ExecutionException.class,
                    () -> anchor.done().get(5, TimeUnit.SECONDS));
            var held = bridge.beginDataAdmissionFromRuntime(child, descendant.generation());
            assertNotNull(held);
            try {
                recovery.retireRestartManagedCohort(nodes.get(1), strategy);
                assertFalse(bridge.mayAdmitFromRuntime(nodes.get(2), later.generation()));
                assertFalse(bridge.mayAdmitFromRuntime(child, descendant.generation()));
                assertEquals(1, bridge.dataInFlightInSubtree(nodes.get(2)));
                assertFalse(recovery.acknowledgeRetiredCohortMember(
                        nodes.get(1), nodes.get(2), later.generation()));
                assertEquals(0, verifierCalls.get(), "logical obligations precede physical oracle");
                assertNull(bridge.beginDataAdmissionFromRuntime(child, descendant.generation()));
            } finally {
                bridge.finishDataAdmissionFromRuntime(held, false);
            }
            assertTrue(later.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(descendant.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, bridge.dataInFlightInSubtree(nodes.get(2)));
            if (strategy == ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL) {
                assertFalse(bridge.mayAdmitFromRuntime(nodes.get(0), earlier.generation()));
                control.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertTrue(earlier.isAlive(), "fenced but no retirement request before preceding receipt");
            } else {
                assertTrue(earlier.isAlive());
                assertTrue(bridge.mayAdmitFromRuntime(nodes.get(0), earlier.generation()));
            }
            int selectedCount = strategy == ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL ? 3 : 2;
            var budget = recovery.cohortBudgetPlan(nodes.get(1));
            assertEquals(ActorSupervisorRestartCircuit.DecisionKind.RESTART, budget.kind());
            assertEquals(selectedCount, budget.chargedRestarts());
            assertEquals(selectedCount, recovery.cohortBudgetSnapshot(nodes.get(1)).acceptedReplacementRestarts());
            assertEquals(0, recovery.cohortBudgetSnapshot(nodes.get(1)).quiescedPendingReplacements());
            assertEquals(selectedCount, recovery.cohortQuiescenceRemaining(nodes.get(1)));
            var factories = java.util.Collections.nCopies(selectedCount, dormantFactory());
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence(), factories));
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(1), anchor.generation()), "wrong receipt order");
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(2), later.generation() + 1), "stale generation");
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(2), later.generation()), "wrong anchor");
            assertEquals(0, verifierCalls.get());
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(2), later.generation()), "physical release not certified");
            assertEquals(selectedCount, recovery.cohortQuiescenceRemaining(nodes.get(1)));
            release.set(true);
            assertTrue(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(2), later.generation()));
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(2), later.generation()), "duplicate receipt");
            assertEquals(1, recovery.cohortBudgetSnapshot(nodes.get(1)).quiescedPendingReplacements());
            int callsBeforePending = verifierCalls.get();
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(1), anchor.generation()), "failure not acknowledged");
            assertEquals(callsBeforePending, verifierCalls.get());
            control.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertTrue(earlier.isAlive(), "pending anchor ACK must prevent advancing cancellation");
            assertEquals(1, bridge.pendingCount(), "clean retirement must not forge failures");
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(1)), () -> { }));
            assertTrue(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(1), nodes.get(1), anchor.generation()));
            if (selectedCount == 3) {
                assertTrue(earlier.awaitTermination(5, TimeUnit.SECONDS));
                assertTrue(recovery.acknowledgeRetiredCohortMember(
                        nodes.get(1), nodes.get(0), earlier.generation()));
            } else {
                assertFalse(recovery.acknowledgeRetiredCohortMember(
                        nodes.get(1), nodes.get(0), earlier.generation()));
            }
            assertEquals(0, recovery.cohortQuiescenceRemaining(nodes.get(1)));
            var finalBudget = recovery.cohortBudgetSnapshot(nodes.get(1));
            assertEquals(selectedCount, finalBudget.pendingReplacements());
            assertEquals(selectedCount, finalBudget.quiescedPendingReplacements());
            assertEquals(selectedCount, finalBudget.acceptedReplacementRestarts());
            assertEquals(budget, recovery.cohortBudgetPlan(nodes.get(1)));
            int beforeStaging = runtime.actorCount();
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence() + 1, factories));
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence(), java.util.List.of(dormantFactory())));
            assertEquals(beforeStaging, runtime.actorCount());
            var beforeControl = bridge.snapshot();
            int beforePublished = runtime.publishedActorCountForSupervisor();
            int beforeOutput = runtime.publishedOutputStreamCountForSupervisor();
            long[] staged = recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence(), factories);
            assertEquals(selectedCount, staged.length);
            assertEquals(beforeControl, bridge.snapshot(), "dormant CONTROL IDs must not register nodes");
            assertEquals(beforePublished, runtime.publishedActorCountForSupervisor());
            assertEquals(beforeOutput, runtime.publishedOutputStreamCountForSupervisor());
            assertEquals(beforeStaging + selectedCount, runtime.actorCount());
            for (int i = 1; i < staged.length; i++) assertTrue(staged[i] > staged[i - 1]);
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence(), factories));
            assertThrows(IllegalStateException.class, () -> recovery.discardStagedCohort(
                    nodes.get(1), budget.decisionSequence() + 1));
            recovery.discardStagedCohort(nodes.get(1), budget.decisionSequence());
            assertEquals(beforeStaging, runtime.actorCount());
            assertEquals(beforeControl, bridge.snapshot(), "discard cannot publish dormant CONTROL IDs");
            assertThrows(IllegalStateException.class, () -> recovery.discardStagedCohort(
                    nodes.get(1), budget.decisionSequence()));
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(1), budget.decisionSequence(), factories));
            assertEquals(selectedCount, recovery.cohortBudgetSnapshot(nodes.get(1)).acceptedReplacementRestarts());
            for (long node : nodes) {
                assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.COHORT_RETIREMENT_ONLY,
                        recovery.restartBlocker(node));
                assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(node));
            }
            assertThrows(IllegalStateException.class,
                    () -> recovery.retireRestartManagedCohort(nodes.get(1), strategy));
            long priorMax = beforeControl.keySet().stream().mapToLong(Long::longValue).max().orElseThrow();
            var probe = runtime.spawnPrivate(dormantFactory());
            long next = recovery.attach(probe, null);
            assertEquals(priorMax + selectedCount + 1L, next,
                    "discarded detached CONTROL identities must never be reused");
            for (long id = priorMax + 1; id < next; ++id)
                assertFalse(bridge.snapshot().containsKey(id));
            assertNull(recovery.controlFault());
        }
    }

    @Test
    void hostCohortRetirementCannotOvertakeOutstandingSingleSlotPermit() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> true);
            ActorRuntime.ActorRef<String> failed = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("single slot");
                    });
            ActorRuntime.ActorRef<String> sibling = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(failed, sibling),
                    new ActorSupervisorRestartCircuit.Config(2, 4, 1000, 0, 0, 0));
            failed.send("fail");
            assertThrows(ExecutionException.class,
                    () -> failed.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            var permit = recovery.reserveRestart(nodes.get(0));
            assertThrows(IllegalStateException.class, () -> recovery.retireRestartManagedCohort(
                    nodes.get(0), ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL));
            assertTrue(bridge.mayAdmitFromRuntime(nodes.get(1), sibling.generation()));
            assertEquals(0L, recovery.restartDelayRemainingNanos(permit));
            assertNull(recovery.controlFault());
        }
    }

    @Test
    void cohortQuiescenceVerificationIsSingleFlightAndRetryableAfterOracleFault()
            throws Exception {
        var entered = new CountDownLatch(1);
        var allowReturn = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var observers = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> {
                        int attempt = calls.incrementAndGet();
                        if (attempt == 1) throw new IllegalStateException("oracle unavailable");
                        entered.countDown();
                        try {
                            if (!allowReturn.await(5, TimeUnit.SECONDS))
                                throw new IllegalStateException("oracle test timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        return true;
                    });
            ActorRuntime.ActorRef<String> failed = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("anchor");
                    });
            ActorRuntime.ActorRef<String> sibling = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(failed, sibling),
                    new ActorSupervisorRestartCircuit.Config(2, 4, 1000, 0, 0, 0));
            sibling.getReady().get(5, TimeUnit.SECONDS);
            failed.send("fail");
            assertThrows(ExecutionException.class, () -> failed.done().get(5, TimeUnit.SECONDS));
            recovery.retireRestartManagedCohort(nodes.get(0),
                    ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL);
            assertTrue(sibling.awaitTermination(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(1), sibling.generation()));
            assertEquals(2, recovery.cohortQuiescenceRemaining(nodes.get(0)));
            var receipt = observers.submit(() -> recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(1), sibling.generation()));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(recovery.acknowledgeRetiredCohortMember(
                        nodes.get(0), nodes.get(1), sibling.generation()));
                assertEquals(2, recovery.cohortQuiescenceRemaining(nodes.get(0)));
                assertEquals(2, calls.get());
            } finally {
                allowReturn.countDown();
            }
            assertTrue(receipt.get(5, TimeUnit.SECONDS));
            assertEquals(1, recovery.cohortQuiescenceRemaining(nodes.get(0)));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            assertTrue(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(0), failed.generation()));
            assertEquals(0, recovery.cohortQuiescenceRemaining(nodes.get(0)));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(0)));
            assertNull(recovery.controlFault());
        } finally {
            allowReturn.countDown();
        }
    }

    @Test
    void sequentialCohortCancellationWaitsForPhysicalReleaseAndPreservesFenceOnQueueFault()
            throws Exception {
        var release = new java.util.concurrent.atomic.AtomicBoolean(false);
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(
                    runtime, bridge, control, ref -> release.get());
            ActorRuntime.ActorRef<String> anchor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> {
                        throw new IllegalStateException("anchor");
                    });
            ActorRuntime.ActorRef<String> middle = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> last = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(anchor, middle, last),
                    new ActorSupervisorRestartCircuit.Config(3, 8, 1000, 0, 0, 0));
            middle.getReady().get(5, TimeUnit.SECONDS);
            last.getReady().get(5, TimeUnit.SECONDS);
            anchor.send("fail");
            assertThrows(ExecutionException.class, () -> anchor.done().get(5, TimeUnit.SECONDS));
            recovery.retireRestartManagedCohort(nodes.get(0),
                    ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL);
            assertTrue(last.awaitTermination(5, TimeUnit.SECONDS));
            control.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertTrue(middle.isAlive(), "no cancellation before later subtree release");
            assertFalse(bridge.mayAdmitFromRuntime(nodes.get(1), middle.generation()));
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(2), last.generation()));
            assertEquals(3, recovery.cohortQuiescenceRemaining(nodes.get(0)));
            control.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertTrue(middle.isAlive(), "physical denial cannot advance CONTROL");
            release.set(true);
            // Fully drain then reject the next coordinator-owned submission.
            // The last generation's receipt cannot be replayed to reopen admission.
            control.shutdown();
            assertTrue(control.awaitTermination(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(2), last.generation()));
            assertNotNull(recovery.controlFault());
            assertFalse(recovery.acknowledgeRetiredCohortMember(
                    nodes.get(0), nodes.get(2), last.generation()));
            assertFalse(bridge.mayAdmitFromRuntime(nodes.get(1), middle.generation()));
            assertEquals(SupervisorEscrowSubtreeRecoveryV1.RestartBlocker.CONTROL_FAILED,
                    recovery.restartBlocker(nodes.get(1)));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(1)));
        }
    }

    @Test
    void cohortBudgetEscalationStillRetiresEverySelectedGeneration() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control, ref -> true);
            ActorRuntime.ActorRef<String> anchor = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("anchor"); });
            ActorRuntime.ActorRef<String> sibling = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var nodes = recovery.attachRestartManagedRoots(java.util.List.of(anchor, sibling),
                    new ActorSupervisorRestartCircuit.Config(2, 1, 1000, 0, 0, 0));
            sibling.getReady().get(5, TimeUnit.SECONDS);
            anchor.send("fail");
            assertThrows(ExecutionException.class, () -> anchor.done().get(5, TimeUnit.SECONDS));
            recovery.retireRestartManagedCohort(nodes.get(0),
                    ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL);
            var plan = recovery.cohortBudgetPlan(nodes.get(0));
            assertEquals(ActorSupervisorRestartCircuit.DecisionKind.ESCALATE, plan.kind());
            assertEquals(0, plan.chargedRestarts());
            assertTrue(sibling.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(recovery.acknowledgeRetiredCohortMember(nodes.get(0), nodes.get(1),
                    sibling.generation()));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(nodes.get(0)), () -> { }));
            assertTrue(recovery.acknowledgeRetiredCohortMember(nodes.get(0), nodes.get(0),
                    anchor.generation()));
            assertEquals(0, recovery.cohortQuiescenceRemaining(nodes.get(0)));
            var budget = recovery.cohortBudgetSnapshot(nodes.get(0));
            assertEquals(0, budget.acceptedReplacementRestarts());
            assertEquals(0, budget.pendingReplacements());
            assertEquals(0, budget.quiescedPendingReplacements());
            assertEquals(1, budget.escalations());
            assertThrows(IllegalStateException.class, () -> recovery.stageRetiredCohort(
                    nodes.get(0), plan.decisionSequence(), java.util.List.of(dormantFactory(), dormantFactory())));
            assertThrows(IllegalStateException.class, () -> recovery.reserveRestart(nodes.get(0)));
            assertNull(recovery.controlFault());
        }
    }

    private static ActorRuntime.BehaviorFactory<String> dormantFactory() {
        return ignored -> { throw new AssertionError("unpublished actor initialized"); };
    }

    @Test
    void dormantCohortReservesCapacityWithoutInitializingAndRejectsForeignHandle() {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 3);
             ActorRuntime foreign = new ActorRuntime()) {
            var predecessor = runtime.spawnPrivate(dormantFactory());
            long old = predecessor.generation();
            var factories = java.util.List.of(dormantFactory(), dormantFactory());
            assertEquals(1, runtime.publishedActorCountForSupervisor());
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor());
            var reservation = runtime.reserveDormantRestartCohort(42, new long[]{old, old}, factories);
            assertEquals(3, runtime.actorCount());
            assertEquals(1, runtime.publishedActorCountForSupervisor(), "staged cells are not published");
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor(), "staged output is not published");
            long[] generations = runtime.dormantRestartGenerations(reservation, 42);
            assertEquals(2, generations.length);
            assertTrue(generations[0] > old);
            assertTrue(generations[1] > generations[0]);
            generations[0] = -1;
            assertTrue(runtime.dormantRestartGenerations(reservation, 42)[0] > old);
            assertThrows(IllegalStateException.class,
                    () -> runtime.spawnPrivate(dormantFactory()));
            assertThrows(IllegalStateException.class,
                    () -> foreign.discardDormantRestartCohort(reservation, 42));
            assertThrows(IllegalStateException.class,
                    () -> runtime.discardDormantRestartCohort(reservation, 43));
            assertEquals(3, runtime.actorCount());
            var claim = new CohortStagingClaimV1<ActorRuntime.DormantRestartCohort>(42);
            claim.begin(42);
            claim.finishReservation(reservation);
            assertTrue(claim.ownsStaged(42, reservation));
            runtime.discardDormantRestartCohort(reservation, 42);
            assertFalse(claim.ownsStaged(42, reservation), "runtime disposal invalidates staged authority");
            assertThrows(IllegalStateException.class, () -> claim.takeForDiscard(42));
            var retry = new CohortStagingClaimV1<ActorRuntime.DormantRestartCohort>(42);
            retry.begin(42);
            assertThrows(IllegalStateException.class, () -> retry.finishReservation(reservation));
            retry.failReservation();
            assertTrue(reservation.cleanupReleased());
            assertFalse(claim.reconcileReleased(43));
            assertTrue(claim.reconcileReleased(42));
            assertFalse(claim.reconcileReleased(42));
            assertEquals(CohortStagingClaimV1.Phase.CLOSED, claim.phase());
            runtime.discardOwnedDormantRestartCohort(reservation, 42);
            assertThrows(IllegalStateException.class,
                    () -> foreign.discardOwnedDormantRestartCohort(reservation, 42));
            assertEquals(1, runtime.actorCount());
            assertEquals(1, runtime.publishedActorCountForSupervisor());
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor());
            assertThrows(IllegalStateException.class,
                    () -> runtime.discardDormantRestartCohort(reservation, 42));
            assertThrows(IllegalStateException.class,
                    () -> runtime.dormantRestartGenerations(reservation, 42));
            assertEquals(1, runtime.actorCount());
        }
    }

    @Test
    void dormantCohortPartialCapacityFailureRefundsOnlyCompletedCleanup() {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 3)) {
            var predecessor = runtime.spawnPrivate(dormantFactory());
            long old = predecessor.generation();
            var three = java.util.List.of(dormantFactory(), dormantFactory(), dormantFactory());
            assertThrows(IllegalStateException.class,
                    () -> runtime.reserveDormantRestartCohort(1, new long[]{old, old, old}, three));
            assertEquals(1, runtime.actorCount(), "partial reservation must roll back");
            assertEquals(1, runtime.publishedActorCountForSupervisor());
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor());
            var two = java.util.List.of(dormantFactory(), dormantFactory());
            var next = runtime.reserveDormantRestartCohort(2, new long[]{old, old}, two);
            assertEquals(3, runtime.actorCount());
            runtime.discardDormantRestartCohort(next, 2);
            assertEquals(1, runtime.actorCount());
            assertThrows(IllegalStateException.class,
                    () -> runtime.reserveDormantRestartCohort(3, new long[]{old, Long.MAX_VALUE - 1}, two));
            assertEquals(1, runtime.actorCount(), "stale generation failure must roll back prefix");
            assertEquals(1, runtime.publishedActorCountForSupervisor());
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor());
        }
    }

    @Test
    void runtimeCloseDrainsAbandonedDormantCohortsAndInvalidatesHandles() {
        ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(), 4);
        try {
            var predecessor = runtime.spawnPrivate(dormantFactory());
            long old = predecessor.generation();
            var first = runtime.reserveDormantRestartCohort(1, new long[]{old},
                    java.util.List.of(dormantFactory()));
            var second = runtime.reserveDormantRestartCohort(2, new long[]{old, old},
                    java.util.List.of(dormantFactory(), dormantFactory()));
            assertEquals(4, runtime.actorCount());
            assertEquals(1, runtime.publishedActorCountForSupervisor());
            assertEquals(1, runtime.publishedOutputStreamCountForSupervisor());
            runtime.close();
            assertEquals(0, runtime.actorCount());
            assertEquals(0, runtime.publishedActorCountForSupervisor());
            assertEquals(0, runtime.publishedOutputStreamCountForSupervisor());
            assertThrows(IllegalStateException.class, () -> runtime.dormantRestartGenerations(first, 1));
            assertThrows(IllegalStateException.class, () -> runtime.discardDormantRestartCohort(second, 2));
            assertTrue(first.cleanupReleased());
            assertTrue(second.cleanupReleased());
            // Staging may fail after runtime close has already drained the fresh
            // reservation. Exact owned rollback must not report a false fault.
            runtime.discardOwnedDormantRestartCohort(first, 1);
            runtime.discardOwnedDormantRestartCohort(second, 2);
            assertThrows(IllegalStateException.class,
                    () -> runtime.discardOwnedDormantRestartCohort(first, 2));
            assertEquals(0, runtime.actorCount());
            assertThrows(IllegalStateException.class, () -> runtime.reserveDormantRestartCohort(3,
                    new long[]{old}, java.util.List.of(dormantFactory())));
        } finally {
            runtime.close();
        }
    }
}
