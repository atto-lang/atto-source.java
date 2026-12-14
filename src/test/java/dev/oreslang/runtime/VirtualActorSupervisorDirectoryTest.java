package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class VirtualActorSupervisorDirectoryTest {
    private static final String TENANT = "tenant-virtual-shop";

    private static ActorRuntime runtime(ActorRuntime.ControlDispatcher dispatcher) {
        return new ActorRuntime(IsolatePolicy.developer(),
                ActorRuntime.DispatcherConfig.defaults(),
                ActorRuntime.TurnExecutor.direct(), dispatcher);
    }

    private static ActorRuntime.BehaviorFactory<String> behavior() {
        return factory -> (message, context) -> { };
    }

    private static ActorRuntime.ActorRef<String> spawnManaged(
            ActorRuntime.ActorGroup group) throws Exception {
        var actor = group.spawnWorker(ActorRuntime.ActorKind.SHARED,
                IsolatePolicy.developer(), behavior());
        actor.getReady().get(5, TimeUnit.SECONDS);
        return actor;
    }

    private static ActorRuntime.ControlDispatcher pooled(ExecutorService pool) {
        return turn -> OresFuture.fromCallback(done -> pool.execute(() -> {
            try {
                turn.run();
                done.resolve(null);
            } catch (Throwable failure) {
                done.reject(failure);
            }
        }));
    }

    @Test
    void inspectByIdAndAddressRunsOnRealControlAndReportsActualManagedWorker() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor();
             var runtime = runtime(pooled(pool))) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor);
                 var directory = supervisor.virtualActorDirectory(TENANT, 16, 16)) {
                var actor = spawnManaged(group);
                var logical = directory.resolve("ShoppingCart", "cart-42");
                long activationGeneration = directory.bindActivation(logical, actor);
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(4));

                var byId = directory.requestInspect(grant, session, logical.identity(),
                        TimeUnit.SECONDS.toNanos(3)).toCompletableFuture()
                        .get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals("ACTIVE", byId.lifecycle().name());
                assertEquals(supervisor.id(), byId.supervisorId());
                assertEquals(logical.identity(), byId.identity());
                assertEquals(actor.id(), byId.actorId().orElseThrow());
                assertEquals(actor.generation(), byId.actorReferenceGeneration());
                assertEquals(activationGeneration, byId.activationGeneration());
                assertTrue(byId.partial());

                var byAddress = directory.requestInspectAddress(grant, session, byId.address(),
                        TimeUnit.SECONDS.toNanos(3)).toCompletableFuture()
                        .get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals(byId.identity(), byAddress.identity());
                assertEquals(byId.lifecycle(), byAddress.lifecycle());
                assertEquals(byId.activationGeneration(), byAddress.activationGeneration());
                assertEquals(byId.actorId(), byAddress.actorId());
                assertEquals(0, directory.pendingInspectionCount());
                actor.stop();
                actor.done().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void onePhysicalWorkerCannotBackTwoLogicalIdentities() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor);
                 var directory = supervisor.virtualActorDirectory(TENANT, 8, 4)) {
                var first = spawnManaged(group);
                var second = spawnManaged(group);
                try {
                    var a = directory.resolve("Cart", "one");
                    var b = directory.resolve("Cart", "two");
                    long firstGeneration = directory.bindActivation(a, first);
                    var rejected = directory.prepareActivation(b, "default");
                    long burned = rejected.descriptor().logicalGeneration();
                    assertThrows(IllegalStateException.class,
                            () -> directory.publishActivation(rejected, first));
                    long secondGeneration = directory.bindActivation(b, second);
                    assertTrue(secondGeneration > burned);
                    assertTrue(secondGeneration > firstGeneration);
                } finally {
                    first.stop();
                    second.stop();
                    first.done().get(5, TimeUnit.SECONDS);
                    second.done().get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void activationBindingRejectsWorkerOwnedByAnotherSupervisor() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var expected = runtime.createSupervisor();
            var other = runtime.createSupervisor();
            try (var expectedGroup = runtime.createActorGroup(expected);
                 var otherGroup = runtime.createActorGroup(other);
                 var directory = new VirtualActorSupervisorDirectory(
                         runtime, expected, TENANT, 8, 4)) {
                var worker = spawnManaged(otherGroup);
                var logical = directory.resolve("Cart", "forged-owner");
                assertThrows(SecurityException.class,
                        () -> directory.bindActivation(logical, worker));
                worker.stop();
                worker.done().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void physicalActorCompletionReleasesLogicalActivationAndReplacementGetsNewGeneration()
            throws Exception {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor);
                 var directory = new VirtualActorSupervisorDirectory(
                         runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "42");
                var first = spawnManaged(group);
                long firstGeneration = directory.bindActivation(logical, first);
                first.stop();
                first.done().get(5, TimeUnit.SECONDS);

                // done() includes finalization and TurnExecutor exit. The directory's
                // runtime-owned completion callback reconciles the old generation.
                var replacement = spawnManaged(group);
                long secondGeneration = directory.bindActivation(logical, replacement);
                assertTrue(secondGeneration > firstGeneration);
                assertNotEquals(first.id(), replacement.id());

                replacement.stop();
                replacement.done().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void missingControlDispatcherFailsClosedWithoutInlineFallback() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor);
                 var directory = new VirtualActorSupervisorDirectory(
                         runtime, supervisor, TENANT, 8, 4)) {
                var actor = spawnManaged(group);
                var logical = directory.resolve("Cart", "42");
                directory.bindActivation(logical, actor);
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(4));
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> directory.requestInspect(grant, session, logical.identity(),
                                TimeUnit.SECONDS.toNanos(2)).toCompletableFuture()
                                .get(5, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.RejectedExecutionException.class,
                        failure.getCause());
                assertEquals(0, directory.pendingInspectionCount());
                actor.stop();
                actor.done().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void queuedTimeoutFencesLateCaptureButRetainsGlobalCreditUntilPhysicalDrain() throws Exception {
        java.util.ArrayDeque<Runnable> queued = new java.util.ArrayDeque<>();
        ActorRuntime.ControlDispatcher queuedControl = turn ->
                OresFuture.fromCallback(done -> queued.addLast(() -> {
                    try {
                        turn.run();
                        done.resolve(null);
                    } catch (Throwable failure) {
                        done.reject(failure);
                    }
                }));
        try (ExecutorService worker = Executors.newSingleThreadExecutor();
             var runtime = runtime(queuedControl);
             var directory = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            Object session = new Object();
            var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(3));
            var logical = directory.resolve("Cart", "queued-timeout");

            var first = directory.requestInspect(grant, session, logical,
                    TimeUnit.MILLISECONDS.toNanos(20)).toCompletableFuture();
            var firstFailure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> first.get(2, TimeUnit.SECONDS));
            assertInstanceOf(java.util.concurrent.TimeoutException.class, firstFailure.getCause());
            assertEquals(1, directory.pendingInspectionCount());

            // The grant is reusable after queued cancellation, but the old
            // request continues to consume global CONTROL capacity until drain.
            // Its old callback has lost the QUEUED->RUNNING race and cannot capture.
            var second = directory.requestInspect(grant, session, logical,
                    TimeUnit.SECONDS.toNanos(1)).toCompletableFuture();
            assertEquals(2, directory.pendingInspectionCount());
            worker.submit(queued.removeFirst()).get(5, TimeUnit.SECONDS);
            assertEquals(1, directory.pendingInspectionCount());
            worker.submit(queued.removeFirst()).get(5, TimeUnit.SECONDS);
            assertEquals(logical.identity(), second.get(5, TimeUnit.SECONDS).identity());
            assertEquals(0, directory.pendingInspectionCount());
        }
    }

    @Test
    void queuedTimeoutCallbackCanReuseGrantBeforeOldControlDrains() throws Exception {
        var queued = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        ActorRuntime.ControlDispatcher queuedControl = turn ->
                OresFuture.fromCallback(done -> queued.add(() -> {
                    try {
                        turn.run();
                        done.resolve(null);
                    } catch (Throwable failure) {
                        done.reject(failure);
                    }
                }));
        try (ExecutorService worker = Executors.newSingleThreadExecutor();
             var runtime = runtime(queuedControl);
             var directory = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            Object session = new Object();
            var grant = directory.issueInspectionGrant(session, VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
            var logical = directory.resolve("Cart", "callback-timeout");
            var first = directory.requestInspect(grant, session, logical,
                    TimeUnit.MILLISECONDS.toNanos(100)).toCompletableFuture();
            try {
                var next = first.handle((value, failure) -> {
                    assertNull(value);
                    var cause = failure instanceof java.util.concurrent.CompletionException
                            ? failure.getCause() : failure;
                    assertInstanceOf(java.util.concurrent.TimeoutException.class, cause);
                    assertEquals(1, directory.pendingInspectionCount());
                    return directory.requestInspect(grant, session, logical,
                            TimeUnit.SECONDS.toNanos(5)).toCompletableFuture();
                }).get(3, TimeUnit.SECONDS);
                assertEquals(2, directory.pendingInspectionCount());
                Runnable oldTurn = queued.poll(2, TimeUnit.SECONDS);
                assertNotNull(oldTurn);
                worker.submit(oldTurn).get(3, TimeUnit.SECONDS);
                assertEquals(1, directory.pendingInspectionCount());
                Runnable newTurn = queued.poll(2, TimeUnit.SECONDS);
                assertNotNull(newTurn);
                worker.submit(newTurn).get(3, TimeUnit.SECONDS);
                assertEquals(logical.identity(), next.get(3, TimeUnit.SECONDS).identity());
                assertEquals(0, directory.pendingInspectionCount());
            } finally {
                Runnable turn;
                while ((turn = queued.poll()) != null)
                    worker.submit(turn).get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void synchronousDispatchRejectionAfterStartWaitsForPhysicalRetirement() throws Exception {
        var controlThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var lockRef = new java.util.concurrent.atomic.AtomicReference<Object>();
        var calls = new AtomicInteger();
        var rejected = new java.util.concurrent.RejectedExecutionException("after-start rejection");
        try (ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "inspection-rejection-control");
            controlThread.set(thread);
            return thread;
        })) {
            ActorRuntime.ControlDispatcher dispatcher = turn -> {
                if (calls.getAndIncrement() != 0) return pooled(worker).execute(turn);
                worker.execute(turn);
                // The requesting thread holds the actual snapshot monitor. Wait
                // for this exact carrier to block there, proving phase=running
                // and that the callback cannot physically retire yet.
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                int monitorId = System.identityHashCode(lockRef.get());
                var mx = java.lang.management.ManagementFactory.getThreadMXBean();
                boolean blocked = false;
                while (System.nanoTime() < end) {
                    Thread thread = controlThread.get();
                    if (thread != null) {
                        var info = mx.getThreadInfo(thread.threadId());
                        if (info != null && info.getThreadState() == Thread.State.BLOCKED
                                && info.getLockInfo() != null
                                && info.getLockInfo().getIdentityHashCode() == monitorId
                                && info.getLockOwnerId() == Thread.currentThread().threadId()) {
                            blocked = true;
                            break;
                        }
                    }
                    Thread.yield();
                }
                assertTrue(blocked, "capture never reached the held snapshot monitor");
                throw rejected;
            };
            try (var runtime = runtime(dispatcher);
                 var directory = new VirtualActorSupervisorDirectory(
                         runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "sync-reject");
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session,
                        VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
                var field = VirtualActorSupervisorDirectory.class.getDeclaredField("stateLock");
                field.setAccessible(true);
                Object monitor = field.get(directory);
                lockRef.set(monitor);
                CompletableFuture<VirtualActorSupervisorDirectory.Snapshot> first;
                try {
                    synchronized (monitor) {
                        first = directory.requestInspect(grant, session, logical,
                                TimeUnit.SECONDS.toNanos(5)).toCompletableFuture();
                        assertFalse(first.isDone(), "dispatch failure must not precede physical retirement");
                        assertEquals(1, directory.pendingInspectionCount());
                        assertThrows(IllegalStateException.class, () ->
                                directory.requestInspect(grant, session, logical,
                                        TimeUnit.SECONDS.toNanos(2)));
                    }
                } finally {
                    // Also drain the worker when the baseline assertion fails.
                    worker.submit(() -> {}).get(3, TimeUnit.SECONDS);
                }
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> first.get(3, TimeUnit.SECONDS));
                assertSame(rejected, failure.getCause());
                assertEquals(0, directory.pendingInspectionCount());
                var successor = directory.requestInspect(grant, session, logical,
                        TimeUnit.SECONDS.toNanos(2)).toCompletableFuture().get(3, TimeUnit.SECONDS);
                assertEquals(logical.identity(), successor.identity());
                assertEquals(0, directory.pendingInspectionCount());
            }
        }
    }

    @Test
    void closeFencePreventsInspectionAdmissionBeforeFacadeRelease() throws Exception {
        var queued = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var requesterThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var started = new java.util.concurrent.CountDownLatch(1);
        ActorRuntime.ControlDispatcher dispatcher = turn ->
                OresFuture.fromCallback(done -> queued.add(() -> {
                    try {
                        turn.run();
                        done.resolve(null);
                    } catch (Throwable failure) {
                        done.reject(failure);
                    }
                }));
        try (ExecutorService requester = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "inspection-close-requester");
            requesterThread.set(thread);
            return thread;
        }); ExecutorService control = Executors.newSingleThreadExecutor();
             var runtime = runtime(dispatcher);
             var directory = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            Object session = new Object();
            var logical = directory.resolve("Cart", "close-fence");
            var grant = directory.issueInspectionGrant(session,
                    VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
            var field = VirtualActorSupervisorDirectory.class.getDeclaredField("stateLock");
            field.setAccessible(true);
            Object monitor = field.get(directory);
            java.util.concurrent.Future<java.util.concurrent.CompletionStage<VirtualActorSupervisorDirectory.Snapshot>> submitted;
            try {
                synchronized (monitor) {
                    submitted = requester.submit(() -> {
                        started.countDown();
                        return directory.requestInspect(grant, session, logical,
                                TimeUnit.SECONDS.toNanos(4));
                    });
                    assertTrue(started.await(2, TimeUnit.SECONDS));
                    var mx = java.lang.management.ManagementFactory.getThreadMXBean();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    boolean blocked = false;
                    while (System.nanoTime() < end && queued.isEmpty() && !submitted.isDone()) {
                        Thread t = requesterThread.get();
                        if (t != null) {
                            var info = mx.getThreadInfo(t.threadId());
                            if (info != null && info.getThreadState() == Thread.State.BLOCKED
                                    && info.getLockInfo() != null
                                    && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)
                                    && info.getLockOwnerId() == Thread.currentThread().threadId()) {
                                blocked = true;
                                break;
                            }
                        }
                        Thread.yield();
                    }
                    assertTrue(blocked && queued.isEmpty(),
                            "inspection admission bypassed directory close fence");
                    assertEquals(0, directory.pendingInspectionCount());
                    directory.close();
                }
                var denied = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> submitted.get(3, TimeUnit.SECONDS));
                assertInstanceOf(SecurityException.class, denied.getCause());
                assertEquals(0, directory.pendingInspectionCount());
                assertTrue(queued.isEmpty());
            } finally {
                // On the original implementation, drain the illegally admitted
                // turn before the facade's automatic close.
                Runnable turn;
                while ((turn = queued.poll()) != null)
                    control.submit(turn).get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void fullPhysicalInspectionCapacityDenialAndReplayConserveCredits() throws Exception {
        var queued = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var firstRaw = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        ActorRuntime.ControlDispatcher dispatcher = turn ->
                OresFuture.fromCallback(done -> {
                    firstRaw.compareAndSet(null, turn);
                    queued.add(() -> {
                        try {
                            turn.run();
                            done.resolve(null);
                        } catch (Throwable failure) {
                            done.reject(failure);
                        }
                    });
                });
        try (ExecutorService worker = Executors.newSingleThreadExecutor();
             var runtime = runtime(dispatcher);
             var directory = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            var logical = directory.resolve("Cart", "full-credit");
            Object session = new Object();
            int capacity = VirtualActorSupervisorDirectory.MAX_PENDING_INSPECTIONS;
            var reusable = directory.issueInspectionGrant(session,
                    VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
            var live = new java.util.ArrayList<CompletableFuture<VirtualActorSupervisorDirectory.Snapshot>>();
            try {
                var timedOut = directory.requestInspect(reusable, session, logical,
                        TimeUnit.MILLISECONDS.toNanos(30)).toCompletableFuture();
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> timedOut.get(3, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.TimeoutException.class, failure.getCause());
                assertEquals(1, directory.pendingInspectionCount());
                for (int i = 1; i < capacity; i++) {
                    var grant = directory.issueInspectionGrant(session,
                            VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
                    live.add(directory.requestInspect(grant, session, logical,
                            TimeUnit.SECONDS.toNanos(5)).toCompletableFuture());
                }
                assertEquals(capacity, directory.pendingInspectionCount());
                assertEquals(capacity, queued.size());
                for (int i = 0; i < 3; i++) {
                    var denied = assertThrows(IllegalStateException.class, () ->
                            directory.requestInspect(reusable, session, logical,
                                    TimeUnit.SECONDS.toNanos(5)));
                    assertTrue(denied.getMessage().contains("capacity exhausted"),
                            "capacity denial must not consume the reusable grant");
                    assertEquals(capacity, directory.pendingInspectionCount());
                    assertEquals(capacity, queued.size());
                }
                assertThrows(IllegalStateException.class, directory::close);
                var oldTurn = queued.poll(2, TimeUnit.SECONDS);
                assertNotNull(oldTurn);
                worker.submit(oldTurn).get(3, TimeUnit.SECONDS);
                assertEquals(capacity - 1, directory.pendingInspectionCount());
                var successor = directory.requestInspect(reusable, session, logical,
                        TimeUnit.SECONDS.toNanos(5)).toCompletableFuture();
                live.add(successor);
                assertEquals(capacity, directory.pendingInspectionCount());
                // Re-deliver the already-retired raw callback, without its
                // transport wrapper. It cannot retire the successor's credit.
                assertNotNull(firstRaw.get());
                worker.submit(firstRaw.get()).get(3, TimeUnit.SECONDS);
                assertEquals(capacity, directory.pendingInspectionCount());
                assertFalse(successor.isDone());
                var busy = assertThrows(IllegalStateException.class, () ->
                        directory.requestInspect(reusable, session, logical,
                                TimeUnit.SECONDS.toNanos(5)));
                assertTrue(busy.getMessage().contains("outstanding request"));
                assertEquals(capacity, queued.size());
            } finally {
                Runnable turn;
                while ((turn = queued.poll()) != null)
                    worker.submit(turn).get(3, TimeUnit.SECONDS);
            }
            assertEquals(capacity, live.size());
            for (var result : live)
                assertEquals(logical.identity(), result.get(3, TimeUnit.SECONDS).identity());
            assertEquals(0, directory.pendingInspectionCount());
        }
    }

    private record InspectionHistory(int operation, int begin, int end, boolean accepted) {}

    // Independent serial specification: start full; two independent admissions
    // compete with one physical retirement. Enumerate every order that respects
    // observed real-time precedence, then compare results and final debt.
    private static boolean inspectionHistoryLinearizable(
            InspectionHistory[] history, int capacity, int finalDebt) {
        int[][] orders = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
        for (int[] order : orders) {
            boolean consistent = true;
            for (int i = 0; i < order.length; i++)
                for (int j = i + 1; j < order.length; j++)
                    if (history[order[j]].end() < history[order[i]].begin())
                        consistent = false;
            int debt = capacity;
            for (int index : order) {
                InspectionHistory h = history[index];
                boolean allowed = h.operation() == 2 ? debt > 0 : debt < capacity;
                if (h.accepted() != allowed) consistent = false;
                if (allowed) debt += h.operation() == 2 ? -1 : 1;
            }
            if (consistent && debt == finalDebt) return true;
        }
        return false;
    }

    @Test
    void concurrentInspectionAdmissionAndRetirementHistoriesAreLinearizable() throws Exception {
        var queued = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        ActorRuntime.ControlDispatcher dispatcher = turn ->
                OresFuture.fromCallback(done -> queued.add(() -> {
                    try {
                        turn.run();
                        done.resolve(null);
                    } catch (Throwable failure) {
                        done.reject(failure);
                    }
                }));
        try (ExecutorService racers = Executors.newFixedThreadPool(3);
             ExecutorService drainWorker = Executors.newSingleThreadExecutor();
             var runtime = runtime(dispatcher);
             var directory = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            var logical = directory.resolve("Cart", "linearizable-capacity");
            Object session = new Object();
            int capacity = VirtualActorSupervisorDirectory.MAX_PENDING_INSPECTIONS;
            int checked = 0;
            for (int mode = 0; mode < 3; mode++) {
                final int schedule = mode;
                for (int round = 0; round < 16; round++) {
                    var results = new java.util.concurrent.ConcurrentLinkedQueue<
                            CompletableFuture<VirtualActorSupervisorDirectory.Snapshot>>();
                    var gate = new java.util.concurrent.CyclicBarrier(4);
                    var admissionsDone = new java.util.concurrent.CountDownLatch(2);
                    var retirementDone = new java.util.concurrent.CountDownLatch(1);
                    var sequence = new AtomicInteger();
                    var pending = new java.util.ArrayList<
                            java.util.concurrent.Future<InspectionHistory>>();
                    try {
                        for (int i = 0; i < capacity; i++) {
                            var grant = directory.issueInspectionGrant(session,
                                    VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
                            results.add(directory.requestInspect(grant, session, logical,
                                    TimeUnit.SECONDS.toNanos(5)).toCompletableFuture());
                        }
                        assertEquals(capacity, directory.pendingInspectionCount());
                        Runnable old = queued.poll(2, TimeUnit.SECONDS);
                        assertNotNull(old);
                        for (int i = 0; i < 2; i++) {
                            final int operation = i;
                            var grant = directory.issueInspectionGrant(session,
                                    VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
                            pending.add(racers.submit(() -> {
                                try {
                                    gate.await(2, TimeUnit.SECONDS);
                                    if (schedule == 1)
                                        assertTrue(retirementDone.await(2, TimeUnit.SECONDS));
                                    int begin = sequence.incrementAndGet();
                                    boolean accepted;
                                    try {
                                        results.add(directory.requestInspect(grant, session, logical,
                                                TimeUnit.SECONDS.toNanos(5)).toCompletableFuture());
                                        accepted = true;
                                    } catch (IllegalStateException denied) {
                                        assertTrue(denied.getMessage().contains("capacity exhausted"),
                                                "unexpected admission denial: " + denied);
                                        accepted = false;
                                    }
                                    return new InspectionHistory(operation, begin,
                                            sequence.incrementAndGet(), accepted);
                                } finally {
                                    admissionsDone.countDown();
                                }
                            }));
                        }
                        pending.add(racers.submit(() -> {
                            try {
                                gate.await(2, TimeUnit.SECONDS);
                                if (schedule == 2)
                                    assertTrue(admissionsDone.await(2, TimeUnit.SECONDS));
                                int begin = sequence.incrementAndGet();
                                old.run();
                                return new InspectionHistory(2, begin,
                                        sequence.incrementAndGet(), true);
                            } finally {
                                retirementDone.countDown();
                            }
                        }));
                        gate.await(2, TimeUnit.SECONDS);
                        InspectionHistory[] history = new InspectionHistory[3];
                        for (int i = 0; i < history.length; i++)
                            history[i] = pending.get(i).get(3, TimeUnit.SECONDS);
                        int observed = directory.pendingInspectionCount();
                        assertEquals(queued.size(), observed);
                        assertTrue(inspectionHistoryLinearizable(history, capacity, observed),
                                () -> "nonlinearizable " + java.util.Arrays.toString(history)
                                        + " debt=" + observed);
                        // The oracle must reject an impossible double admission,
                        // even when the final count is forged to match both.
                        var impossible = history.clone();
                        for (int i = 0; i < 2; i++)
                            impossible[i] = new InspectionHistory(i, history[i].begin(),
                                    history[i].end(), true);
                        assertFalse(inspectionHistoryLinearizable(impossible, capacity, capacity + 1));
                        if (schedule == 1) assertEquals(capacity, observed);
                        if (schedule == 2) assertEquals(capacity - 1, observed);
                        checked++;
                    } finally {
                        // Join any submitted racers before draining their queue.
                        for (var future : pending)
                            if (!future.isDone()) {
                                try { future.get(3, TimeUnit.SECONDS); }
                                catch (java.util.concurrent.ExecutionException ignored) { }
                            }
                        Runnable turn;
                        while ((turn = queued.poll()) != null)
                            drainWorker.submit(turn).get(3, TimeUnit.SECONDS);
                    }
                    for (var result : results)
                        assertEquals(logical.identity(), result.get(3, TimeUnit.SECONDS).identity());
                    assertEquals(0, directory.pendingInspectionCount());
                }
            }
            assertEquals(48, checked);
        }
    }

    @Test
    void grantsAreBoundToSessionTenantAndSupervisorScope() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "42");
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(4));
                assertThrows(SecurityException.class, () -> directory.requestInspect(
                        grant, new Object(), logical.identity(), 1_000_000));
                var foreign = new VirtualActorActivationRegistry.Identity(
                        "other-tenant", "7:defaultCart", "42");
                assertThrows(SecurityException.class, () -> directory.requestInspect(
                        grant, session, foreign, 1_000_000));
                directory.revoke(grant);
                assertThrows(SecurityException.class, () -> directory.requestInspect(
                        grant, session, logical.identity(), 1_000_000));
                assertEquals(0, directory.pendingInspectionCount());
            }
        }
    }
    @Test
    void supervisorOwnershipIsUniqueAcrossDirectoriesAndFailedClaimDoesNotLeakQuota() {
        try (var runtime = new ActorRuntime()) {
            var firstSupervisor = runtime.createSupervisor();
            var secondSupervisor = runtime.createSupervisor();
            try (var first = new VirtualActorSupervisorDirectory(
                         runtime, firstSupervisor, TENANT, 8, 4);
                 var second = new VirtualActorSupervisorDirectory(
                         runtime, secondSupervisor, TENANT, 1, 4)) {
                first.resolve("Cart", "same-logical-id");
                assertThrows(SecurityException.class,
                        () -> second.resolve("Cart", "same-logical-id"));
                // Failed ownership admission removes its unactivated local slot.
                assertEquals("another-logical-id",
                        second.resolve("Cart", "another-logical-id").identity().key());
            }
        }
    }

    @Test
    void activationPlanProvidesStableOpaquePersistenceKeyAndBindsNamespace() {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var alpha = directory.resolve("billing", "Account", "42");
                var same = directory.resolve("billing", "Account", "42");
                var otherNamespace = directory.resolve("inventory", "Account", "42");
                assertEquals(alpha.identity(), same.identity());
                assertNotEquals(alpha.identity(), otherNamespace.identity());

                var plan = directory.prepareActivation(alpha, "balance");
                var descriptor = plan.descriptor();
                assertEquals(TENANT, descriptor.persistenceKey().tenant());
                assertEquals("balance", descriptor.persistenceKey().state());
                assertTrue(descriptor.persistenceKey().actor().startsWith("va1_"));
                assertEquals(47, descriptor.persistenceKey().actor().length());
                directory.abortActivation(plan);
            }
        }
    }

    @Test
    void persistentActorKeyIsIndependentOfSupervisorAndRuntimeInstance() {
        String firstActorKey;
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("namespace", "Cart", "42");
                var plan = directory.prepareActivation(logical, "state");
                firstActorKey = plan.descriptor().persistenceKey().actor();
                directory.abortActivation(plan);
            }
        }
        try (var runtime = new ActorRuntime()) {
            var differentSupervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, differentSupervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("namespace", "Cart", "42");
                var plan = directory.prepareActivation(logical, "state");
                assertEquals(firstActorKey, plan.descriptor().persistenceKey().actor());
                directory.abortActivation(plan);
            }
        }
    }

    @Test
    void activationGenerationDoesNotResetWhenDirectoryIsRecreatedInSameRuntime() {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            long firstGeneration;
            var identity = new VirtualActorActivationRegistry.Identity(
                    TENANT, "7:defaultCart", "42");
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "42");
                var plan = directory.prepareActivation(logical, "state");
                firstGeneration = plan.descriptor().logicalGeneration();
                directory.abortActivation(plan);
                assertTrue(directory.resolve("Cart", "42").identity().equals(identity));
            }
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "42");
                var plan = directory.prepareActivation(logical, "state");
                assertTrue(plan.descriptor().logicalGeneration() > firstGeneration);
                directory.abortActivation(plan);
            }
        }
    }

    @Test
    void supervisorListingIsBoundedRevisionFencedAndRunsOnControl() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor();
             var runtime = runtime(pooled(pool))) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 16, 4)) {
                directory.resolve("Cart", "c");
                directory.resolve("Cart", "a");
                directory.resolve("Cart", "b");

                var session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(5));
                var first = directory.requestList(grant, session, 1, -1, null,
                        TimeUnit.SECONDS.toNanos(3)).toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(1, first.entries().size());
                assertEquals("a", first.entries().getFirst().identity().key());
                assertTrue(first.nextAfter().isPresent());

                var second = directory.requestList(grant, session, 1, first.revision(),
                        first.nextAfter().orElseThrow(), TimeUnit.SECONDS.toNanos(3))
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(1, second.entries().size());
                assertEquals("b", second.entries().getFirst().identity().key());
                assertEquals(first.revision(), second.revision());

                directory.resolve("Cart", "d");
                var stale = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> directory.requestList(grant, session, 1, second.revision(),
                                second.nextAfter().orElseThrow(), TimeUnit.SECONDS.toNanos(3))
                                .toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertInstanceOf(VirtualActorActivationRegistry.StaleDirectoryPageException.class,
                        stale.getCause());
                assertEquals(0, directory.pendingInspectionCount());
            }
        }
    }

    @Test
    void supervisorListingRejectsInvalidPageBoundsAndForeignCursor() {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var logical = directory.resolve("Cart", "42");
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(4));
                assertThrows(IllegalArgumentException.class,
                        () -> directory.requestList(grant, session, 0, -1, null, 1));
                var foreign = new VirtualActorActivationRegistry.Identity(
                        "other-tenant", "7:defaultCart", "42");
                assertThrows(SecurityException.class,
                        () -> directory.requestList(grant, session, 10, -1, foreign, 1));
                assertEquals(0, directory.pendingInspectionCount());
            }
        }
    }

    @Test
    void oneRuntimeOwnedDirectoryRegistrySurvivesFacadeRecreation() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor();
             var runtime = runtime(pooled(pool))) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                directory.resolve("Cart", "42");
                assertThrows(IllegalStateException.class,
                        () -> new VirtualActorSupervisorDirectory(
                                runtime, supervisor, TENANT, 8, 4));
            }
            // Facade ownership is released, but the registry and logical identity
            // remain in ActorRuntime rather than being recreated as an empty map.
            try (var replacement = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                Object session = new Object();
                var grant = replacement.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(4));
                var page = replacement.requestList(grant, session, 8, -1, null,
                        TimeUnit.SECONDS.toNanos(3)).toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(1, page.entries().size());
                assertEquals("42", page.entries().getFirst().identity().key());
                assertEquals("defaultCart", page.entries().getFirst().identity().declaration()
                        .substring(page.entries().getFirst().identity().declaration().indexOf(':') + 1));
            }
        }
    }

    @Test
    void replacedDirectoryDeniesOldGrantAndIgnoresOldControlReplay() throws Exception {
        var queued = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var rawTurns = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        ActorRuntime.ControlDispatcher dispatcher = turn ->
                OresFuture.fromCallback(done -> {
                    rawTurns.add(turn);
                    queued.add(() -> {
                        try {
                            turn.run();
                            done.resolve(null);
                        } catch (Throwable failure) {
                            done.reject(failure);
                        }
                    });
                });
        try (ExecutorService worker = Executors.newSingleThreadExecutor();
             var runtime = runtime(dispatcher);
             var old = new VirtualActorSupervisorDirectory(
                     runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
            var logical = old.resolve("Cart", "facade-replacement");
            Object session = new Object();
            var oldGrant = old.issueInspectionGrant(session,
                    VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
            try {
                var timedOut = old.requestInspect(oldGrant, session, logical,
                        TimeUnit.MILLISECONDS.toNanos(30)).toCompletableFuture();
                var oldRaw = rawTurns.poll(2, TimeUnit.SECONDS);
                assertNotNull(oldRaw);
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> timedOut.get(3, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.TimeoutException.class, failure.getCause());
                assertEquals(1, old.pendingInspectionCount());
                assertThrows(IllegalStateException.class, old::close);
                var oldTurn = queued.poll(2, TimeUnit.SECONDS);
                assertNotNull(oldTurn);
                worker.submit(oldTurn).get(3, TimeUnit.SECONDS);
                assertEquals(0, old.pendingInspectionCount());
                old.close();

                try (var replacement = new VirtualActorSupervisorDirectory(
                        runtime, runtime.rootSupervisor(), TENANT, 8, 4)) {
                    assertThrows(SecurityException.class, () ->
                            old.requestInspect(oldGrant, session, logical,
                                    TimeUnit.SECONDS.toNanos(2)));
                    assertThrows(SecurityException.class, () ->
                            replacement.requestInspect(oldGrant, session, logical,
                                    TimeUnit.SECONDS.toNanos(2)));
                    assertTrue(queued.isEmpty());
                    assertEquals(0, replacement.pendingInspectionCount());
                    var currentGrant = replacement.issueInspectionGrant(session,
                            VirtualActorSupervisorDirectory.MAX_INSPECTION_TIMEOUT_NANOS);
                    var next = replacement.requestInspect(currentGrant, session, logical,
                            TimeUnit.SECONDS.toNanos(4)).toCompletableFuture();
                    assertEquals(1, replacement.pendingInspectionCount());
                    try {
                        // Replay the original CONTROL Runnable, not the future's
                        // transport wrapper: its phase is already physically retired.
                        worker.submit(oldRaw).get(3, TimeUnit.SECONDS);
                        assertEquals(0, old.pendingInspectionCount());
                        assertEquals(1, replacement.pendingInspectionCount());
                        assertFalse(next.isDone());
                        assertThrows(IllegalStateException.class, () ->
                                replacement.requestInspect(currentGrant, session, logical,
                                        TimeUnit.SECONDS.toNanos(2)));
                    } finally {
                        Runnable turn;
                        while ((turn = queued.poll()) != null)
                            worker.submit(turn).get(3, TimeUnit.SECONDS);
                    }
                    assertEquals(logical.identity(), next.get(3, TimeUnit.SECONDS).identity());
                    assertEquals(0, replacement.pendingInspectionCount());
                }
            } finally {
                Runnable turn;
                while ((turn = queued.poll()) != null)
                    worker.submit(turn).get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void activationOrAdmissionChangeInvalidatesPreviouslyIssuedPageRevision() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor();
             var runtime = runtime(pooled(pool))) {
            var supervisor = runtime.createSupervisor();
            try (var directory = new VirtualActorSupervisorDirectory(
                    runtime, supervisor, TENANT, 8, 4)) {
                var first = directory.resolve("Cart", "a");
                directory.resolve("Cart", "b");
                Object session = new Object();
                var grant = directory.issueInspectionGrant(session, TimeUnit.SECONDS.toNanos(5));
                var page = directory.requestList(grant, session, 1, -1, null,
                        TimeUnit.SECONDS.toNanos(3)).toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertTrue(page.nextAfter().isPresent());

                var plan = directory.prepareActivation(first, "state");
                directory.abortActivation(plan);
                var stale = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> directory.requestList(grant, session, 1, page.revision(),
                                page.nextAfter().orElseThrow(), TimeUnit.SECONDS.toNanos(3))
                                .toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertInstanceOf(VirtualActorActivationRegistry.StaleDirectoryPageException.class,
                        stale.getCause());
                assertEquals(0, directory.pendingInspectionCount());
            }
        }
    }

    @Test
    void failedPhysicalWorkerIsReportedAsFailedWithSanitizedTerminalMetadata() throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor();
             var runtime = runtime(pooled(pool))) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor);
                 var directory = new VirtualActorSupervisorDirectory(
                         runtime, supervisor, TENANT, 8, 4)) {
                ActorRuntime.BehaviorFactory<String> failing = factory ->
                        (message, context) -> { throw new IllegalStateException("private guest failure message"); };
                var actor = group.spawnWorker(ActorRuntime.ActorKind.SHARED,
                        IsolatePolicy.developer(), failing);
                actor.getReady().get(5, TimeUnit.SECONDS);
                var logical = directory.resolve("Cart", "failure-42");
                directory.bindActivation(logical, actor);
                actor.send("fail");
                var doneFailure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> actor.done().get(5, TimeUnit.SECONDS));
                var terminalNotice = assertInstanceOf(ActorRuntime.ActorFailureSnapshotException.class,
                        doneFailure.getCause());
                assertNull(terminalNotice.getCause());
                assertEquals(actor.id(), terminalNotice.notice().actor());
                assertEquals(actor.generation(), terminalNotice.notice().generation());
                assertEquals("java.lang.IllegalStateException", terminalNotice.notice().diagnosticType());
                assertFalse(terminalNotice.getMessage().contains("private guest failure message"));

                Object lastSession = new Object();
                var grant = directory.issueInspectionGrant(lastSession, TimeUnit.SECONDS.toNanos(4));
                VirtualActorSupervisorDirectory.Snapshot snapshot = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < deadline) {
                    snapshot = directory.requestInspect(
                            grant, lastSession, logical.identity(), TimeUnit.SECONDS.toNanos(2))
                            .toCompletableFuture().get(3, TimeUnit.SECONDS).orElseThrow();
                    if (snapshot.lifecycle() != VirtualActorSupervisorDirectory.Lifecycle.TERMINATION_PENDING_RECONCILIATION)
                        break;
                }
                assertNotNull(snapshot);
                assertEquals(VirtualActorSupervisorDirectory.Lifecycle.FAILED, snapshot.lifecycle());
                assertEquals("java.lang.IllegalStateException",
                        snapshot.lastTerminalFailureClass().orElseThrow());
                assertTrue(snapshot.lastTerminalAt().isPresent());
                assertFalse(snapshot.lastTerminalFailureClass().orElseThrow()
                        .contains("private guest failure message"));
            }
        }
    }

    @Test
    void actorTurnCannotAcquireSupervisorVirtualActorDirectory() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var supervisor = runtime.createSupervisor();
            try (var group = runtime.createActorGroup(supervisor)) {
                ActorRuntime.BehaviorFactory<String> captured = factory ->
                        (message, context) -> supervisor.virtualActorDirectory(TENANT, 8, 4);
                assertThrows(SecurityException.class, () -> group.spawnWorker(
                        ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), captured));

                // Construct a genuinely stateless behavior, then attempt the
                // supervisor authority lookup from the actual guest turn.
                ActorRuntime.BehaviorFactory<String> behavior = factory ->
                        (message, context) -> assertThrows(SecurityException.class,
                                () -> context.runtime().rootSupervisor().virtualActorDirectory(TENANT, 8, 4));
                var actor = group.spawnWorker(ActorRuntime.ActorKind.SHARED,
                        IsolatePolicy.developer(), behavior);
                actor.getReady().get(5, TimeUnit.SECONDS);
                actor.send("check");
                actor.drain().get(5, TimeUnit.SECONDS);
                actor.stop();
                actor.done().get(5, TimeUnit.SECONDS);
            }
        }
    }
}
