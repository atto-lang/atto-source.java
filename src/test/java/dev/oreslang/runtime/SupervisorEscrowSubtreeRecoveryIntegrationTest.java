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
    private static final AtomicReference<CountDownLatch> INIT_GATE =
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
                var cancelledInit = assertThrows(ExecutionException.class,
                        () -> cancelled.initialization().get(5, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.CancellationException.class,
                        cancelledInit.getCause());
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
                assertSame(replacement, job.initialization().get(5, TimeUnit.SECONDS));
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
            var initFailure = assertThrows(ExecutionException.class,
                    () -> denied.initialization().get(5, TimeUnit.SECONDS));
            assertSame(failure.getCause(), initFailure.getCause());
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
    void replacementAttachmentDoesNotImplyInitializationAndObserverCannotCancel()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("fail"); });
            long node = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 0, 0, 0), () -> 1L);
            first.send("fail");
            assertThrows(ExecutionException.class, () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(node), () -> { }));
            var permit = recovery.reserveRestart(node);
            var gate = new CountDownLatch(1);
            INIT_GATE.set(gate);
            try {
                var job = recovery.<String>scheduleRestartReplacement(permit, timer, ignored -> {
                    if (!INIT_GATE.get().await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("initializer gate timed out");
                    return (message, turn) -> { };
                });
                var ref = job.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertFalse(job.initialization().isDone());
                assertFalse(job.initialization().cancel(false));
                assertFalse(recovery.cancelRestartJob(job));
                assertFalse(job.initialization().isDone());
                @SuppressWarnings("unchecked")
                ActorRuntime.ActorRef<String> target = (ActorRuntime.ActorRef<String>) ref;
                assertThrows(ActorRuntime.ActorSealedException.class, () -> target.send("before"));
                gate.countDown();
                assertSame(ref, job.initialization().get(5, TimeUnit.SECONDS));
                assertTrue(ref.isAlive());
                assertDoesNotThrow(() -> target.send("after"));
            } finally {
                gate.countDown();
                INIT_GATE.set(null);
            }
        }
    }

    @Test
    void replacementInitializerFailureRejectsReadinessButNotAttachmentReceipt()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> first = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { throw new IllegalStateException("fail"); });
            long node = recovery.attachRestartManagedRoot(first,
                    new ActorSupervisorRestartCircuit.Config(1, 1, 1_000, 0, 0, 0), () -> 1L);
            first.send("fail");
            assertThrows(ExecutionException.class, () -> first.done().get(5, TimeUnit.SECONDS));
            assertTrue(bridge.commitAndAcknowledge(bridge.deliver(node), () -> { }));
            var permit = recovery.reserveRestart(node);
            var job = recovery.<String>scheduleRestartReplacement(permit, timer, ignored -> {
                throw new IllegalArgumentException("replacement initializer failed");
            });
            var ref = job.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            var rejected = assertThrows(ExecutionException.class,
                    () -> job.initialization().get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, rejected.getCause());
            assertEquals("replacement initializer failed", rejected.getCause().getMessage());
            var done = assertThrows(ExecutionException.class,
                    () -> ref.done().get(5, TimeUnit.SECONDS));
            assertSame(done.getCause(), rejected.getCause());
            assertFalse(ref.isAlive());
            assertFalse(job.initialization().cancel(false));
        }
    }


    @Test
    void boundCohortDataRemainsClosedUntilEveryMemberInitializedAndCommit()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> b = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var ledger = new ActorRestartActivation(42,
                    new long[]{old.generation(), old.generation()});
            var readyA = runtime.stageRestartMember(a, ledger, 42, 0);
            var readyB = runtime.stageRestartMember(b, ledger, 42, 1);
            recovery.attach(a, null);
            recovery.attach(b, null);
            assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("before"));
            assertThrows(ActorRuntime.ActorSealedException.class, () -> b.send("before"));
            a.getReady();
            readyA.get(5, TimeUnit.SECONDS);
            assertFalse(readyB.isDone());
            assertFalse(readyB.cancel(false));
            assertFalse(ledger.commit(42));
            assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("partial"));
            b.getReady();
            readyB.get(5, TimeUnit.SECONDS);
            assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("uncommitted"));
            assertThrows(ActorRuntime.ActorSealedException.class, () -> b.send("uncommitted"));
            assertTrue(ledger.commit(42));
            assertDoesNotThrow(() -> a.send("committed"));
            assertDoesNotThrow(() -> b.send("committed"));
        }
    }

    @Test
    void boundCohortInitializerFailureAbortsDataPublicationForReadySibling()
            throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> b = runtime.spawnPrivate(ignored -> {
                throw new IllegalArgumentException("cohort initializer failed");
            });
            var ledger = new ActorRestartActivation(43,
                    new long[]{old.generation(), old.generation()});
            var readyA = runtime.stageRestartMember(a, ledger, 43, 0);
            var readyB = runtime.stageRestartMember(b, ledger, 43, 1);
            recovery.attach(a, null);
            recovery.attach(b, null);
            a.getReady();
            readyA.get(5, TimeUnit.SECONDS);
            b.getReady();
            var failed = assertThrows(ExecutionException.class,
                    () -> readyB.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, failed.getCause());
            assertEquals(ActorRestartActivation.Phase.ROLLING_BACK, ledger.phase());
            assertEquals(2, ledger.retained());
            assertFalse(ledger.commit(43));
            assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("aborted"));
        }
    }


    @Test
    void readyMemberTerminationBeforeCommitKeepsEntireCohortClosed() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            try (ActorRuntime runtime = new ActorRuntime();
                 var control = Executors.newSingleThreadExecutor()) {
                var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
                var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                        ref -> true);
                ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                ActorRuntime.ActorRef<String> b = runtime.spawnPrivate(
                        ignored -> (message, turn) -> { });
                var ledger = new ActorRestartActivation(44,
                        new long[]{old.generation(), old.generation()});
                var readyA = runtime.stageRestartMember(a, ledger, 44, 0);
                var readyB = runtime.stageRestartMember(b, ledger, 44, 1);
                recovery.attach(a, null);
                recovery.attach(b, null);
                a.getReady();
                b.getReady();
                readyA.get(5, TimeUnit.SECONDS);
                readyB.get(5, TimeUnit.SECONDS);
                if (mode == 0) runtime.stop(b);
                else if (mode == 1) runtime.cancel(b);
                else runtime.gracefulStop(b);
                assertEquals(ActorRestartActivation.Phase.ROLLING_BACK, ledger.phase());
                assertFalse(ledger.commit(44));
                assertEquals(2, ledger.retained());
                assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("aborted"));
            }
        }
    }

    @Test
    void terminationAfterCommitDoesNotRetroactivelyAbortPublication() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> b = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var ledger = new ActorRestartActivation(45,
                    new long[]{old.generation(), old.generation()});
            var readyA = runtime.stageRestartMember(a, ledger, 45, 0);
            var readyB = runtime.stageRestartMember(b, ledger, 45, 1);
            recovery.attach(a, null);
            recovery.attach(b, null);
            a.getReady();
            b.getReady();
            readyA.get(5, TimeUnit.SECONDS);
            readyB.get(5, TimeUnit.SECONDS);
            assertTrue(ledger.commit(45));
            runtime.stop(b);
            assertEquals(ActorRestartActivation.Phase.ACTIVE, ledger.phase());
            assertDoesNotThrow(() -> a.send("committed"));
        }
    }


    @Test
    void failedForceRevocationReleasesDeferredPublication() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime();
             var control = Executors.newSingleThreadExecutor();
             var host = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var ledger = new ActorRestartActivation(46, new long[]{old.generation()});
            var ready = runtime.stageRestartMember(a, ledger, 46, 0);
            recovery.attach(a, null);
            a.getReady();
            ready.get(5, TimeUnit.SECONDS);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            runtime.setForceCancellationTreeHook(request -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("revocation gate timed out");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                return false;
            });
            var cancelled = host.submit(() -> assertThrows(IllegalStateException.class,
                    () -> runtime.cancel(a, ActorRuntime.CancellationMode.FORCE_ISOLATED)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var result = new OresFuture<Boolean>(() -> false, () -> { });
                assertTrue(ledger.requestCommit(46, result::completeFromRuntime));
                assertFalse(result.isDone());
                assertThrows(ActorRuntime.ActorSealedException.class, () -> a.send("held"));
                release.countDown();
                cancelled.get(5, TimeUnit.SECONDS);
                assertTrue(result.get(5, TimeUnit.SECONDS));
                assertDoesNotThrow(() -> a.send("published"));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void runtimeCloseFencesFullyInitializedUncommittedMember() throws Exception {
        ActorRuntime runtime = new ActorRuntime();
        try (runtime; var control = Executors.newSingleThreadExecutor()) {
            var bridge = new SupervisorFailureEscrowRuntimeBridgeV1(runtime);
            var recovery = new SupervisorEscrowSubtreeRecoveryV1(runtime, bridge, control,
                    ref -> true);
            ActorRuntime.ActorRef<String> old = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            ActorRuntime.ActorRef<String> a = runtime.spawnPrivate(
                    ignored -> (message, turn) -> { });
            var ledger = new ActorRestartActivation(47, new long[]{old.generation()});
            var ready = runtime.stageRestartMember(a, ledger, 47, 0);
            recovery.attach(a, null);
            a.getReady();
            ready.get(5, TimeUnit.SECONDS);
            runtime.close();
            assertEquals(ActorRestartActivation.Phase.ROLLING_BACK, ledger.phase());
            assertFalse(ledger.commit(47));
            assertEquals(1, ledger.retained());
        }
    }

}
