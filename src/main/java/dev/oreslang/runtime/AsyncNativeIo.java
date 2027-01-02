package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Context-owned host I/O, never executed on an actor or CONTROL carrier.
 *
 * Every admitted operation holds a physical context loan until its worker has
 * left work.call() AND all terminal Future callbacks have drained. A terminal
 * Future is not the proof of physical retirement. close() interrupts workers,
 * explicitly fails queued work that never started, then joins physical worker
 * exit BEFORE closing registered resources. If joining cannot be proven, the
 * context and resources remain quarantined (strongly reachable), not reclaimed.
 */
public final class AsyncNativeIo implements AutoCloseable {
    private static final long CLOSE_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int CONTROL_CAPACITY = 16;
    // Failed close must not permit the model or GC to reclaim live resource
    // owners after a host releases its last direct reference to this object.
    // The only release path is a subsequent verified, successful close().
    private static final Set<AsyncNativeIo> QUARANTINED_IO =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private enum OperationState {
        ADMITTED, RUNNING, RETIRING, RETIRED, CANCELLED_BEFORE_START
    }

    private final ThreadPoolExecutor workers;
    private final ThreadPoolExecutor controlWorkers;
    /** One thread, so files are read and written in the order of the requests. */
    private final ThreadPoolExecutor fileWorker;
    private final Set<Operation<?>> pending = new HashSet<>();
    private final Set<Operation<?>> controls = new HashSet<>();
    private final Set<Operation<?>> files = new HashSet<>();
    private final Set<AutoCloseable> resources =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** Identity, not equals/hashCode: each registered native handle is unique. */
    private final Map<AutoCloseable, ResourceLeaseState> resourceLoans =
            new IdentityHashMap<>();
    /** Counts entire I/O operations from admission through callback drain. */
    private final ConcurrentHashMap<ActorRuntime.ActorId, Integer> actorOperations =
            new ConcurrentHashMap<>();
    private volatile Consumer<ActorRuntime.ActorId> actorLoanRetired = ignored -> { };
    // Bound by the context before actor publication. Root and CONTROL work
    // retain the existing physical loan protocol.
    private volatile ActorRuntime physicalReceiptRuntime;

    synchronized void bindActorPhysicalReceipts(ActorRuntime runtime) {
        Objects.requireNonNull(runtime);
        if (closed || physicalReceiptRuntime != null || !operationsRetiredLocked())
            throw new IllegalStateException("native receipt runtime already active");
        physicalReceiptRuntime = runtime;
    }

    private void finishActorReceipt(Consumer<Throwable> receipt) {
        if (receipt == null) return;
        try { receipt.accept(incompleteReceipt); }
        catch (RuntimeException | Error failure) { recordIncomplete(failure); }
    }
    private final AtomicLong nextResourceGeneration = new AtomicLong();
    private final AtomicLong nextLoanGeneration = new AtomicLong();
    private final ThreadLocal<ActorRuntime.ActorId> currentOperationActor = new ThreadLocal<>();
    /** A resource unregistered while workers have loans stays reachable. */
    private final Set<AutoCloseable> deferredUnregister =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Object shutdownLock = new Object();
    private final ThreadLocal<Boolean> executingWorker =
            ThreadLocal.withInitial(() -> false);
    private final int capacity;
    private int pendingTcp;
    private volatile boolean closed;
    private boolean resourcesRetired;
    /** Guarded by shutdownLock; resource.close() may itself call this.close(). */
    private boolean resourceCloseActive;
    /** Published lock-free to actor finalization gates; mutations synchronized. */
    private volatile Throwable incompleteReceipt;

    /** Immutable receipt identity; actorId is null for root/host operations. */
    record IoLoanIdentity(long resourceGeneration, long loanGeneration,
            ActorRuntime.ActorId actorId) { }

    private static final class ResourceLeaseState {
        final long generation;
        final AutoCloseable resource;
        final ActorRuntime.ActorId registeredBy;
        int active;
        boolean unregistered;
        ResourceLeaseState(long generation, AutoCloseable resource,
                ActorRuntime.ActorId registeredBy) {
            this.generation = generation;
            this.resource = resource;
            this.registeredBy = registeredBy;
        }
    }

    /**
     * Physical resource loan. An old generation or repeated close has no
     * authority to retire a new resource registration.
     */
    final class IoLoan implements AutoCloseable {
        private final ResourceLeaseState lease;
        private final IoLoanIdentity identity;
        private final AtomicBoolean released = new AtomicBoolean();

        private IoLoan(ResourceLeaseState lease, IoLoanIdentity identity) {
            this.lease = lease;
            this.identity = identity;
        }

        IoLoanIdentity identity() { return identity; }

        @Override public void close() {
            if (!released.compareAndSet(false, true)) {
                throw new IllegalStateException("duplicate physical I/O loan receipt");
            }
            ActorRuntime.ActorId retireActor;
            synchronized (AsyncNativeIo.this) {
                if (resourceLoans.get(lease.resource) != lease
                        || lease.generation != identity.resourceGeneration()
                        || lease.active <= 0) {
                    recordIncomplete(new IllegalStateException(
                            "stale physical I/O loan generation/underflow"));
                    throw new IllegalStateException(
                            "stale physical I/O loan cannot retire a resource");
                }
                lease.active--;
                if (lease.active == 0 && lease.unregistered) {
                    resourceLoans.remove(lease.resource);
                    deferredUnregister.remove(lease.resource);
                }
                retireActor = decrementActorOperationLocked(identity.actorId());
                AsyncNativeIo.this.notifyAll();
            }
            notifyActorRetirement(retireActor);
        }
    }

    /**
     * Acquire a loan before touching a registered native resource. The worker
     * incarnation is captured when I/O is admitted on its actor carrier,
     * then restored on the host I/O worker; it is not inferred from threads.
     */
    synchronized IoLoan borrow(AutoCloseable resource) {
        ResourceLeaseState state = resourceLoans.get(Objects.requireNonNull(resource));
        if (closed || state == null || state.unregistered) {
            throw new RejectedExecutionException(
                    "native resource is closed, unregistered or shutdown-sealed");
        }
        // Reserve the nonwrapping receipt identity before mutating any
        // resource/actor loan counts. Exhaustion is a rejected admission,
        // not a physical loan that has no completion receipt.
        if (nextLoanGeneration.get() == Long.MAX_VALUE) {
            throw new RejectedExecutionException("native I/O loan generation exhausted");
        }
        long generation = nextLoanGeneration.incrementAndGet();
        ActorRuntime.ActorId actorId = currentOwnerActor();
        state.active++;
        incrementActorOperationLocked(actorId);
        return new IoLoan(state, new IoLoanIdentity(
                state.generation, generation, actorId));
    }

    /** NIO callbacks hold the same incarnation and resource fences as worker I/O.
     * Release only after the kernel callback and terminal notifications drain. */
    Runnable borrowTcp(java.nio.channels.AsynchronousSocketChannel channel) {
        ActorRuntime runtime = physicalReceiptRuntime;
        Consumer<Throwable> receipt = runtime != null && ActorRuntime.currentActorRuntime() == runtime
                ? runtime.enrollCurrentNativePhysicalOperation() : null;
        final IoLoan loan;
        try {
            synchronized (this) {
                if (pendingTcp >= capacity) throw new RejectedExecutionException("TCP admission capacity exhausted");
                loan = borrow(channel);
                pendingTcp++;
            }
        } catch (RuntimeException | Error denied) {
            finishActorReceipt(receipt);
            throw denied;
        }
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (!released.compareAndSet(false, true)) {
                throw new IllegalStateException("duplicate TCP completion receipt");
            }
            synchronized (this) { pendingTcp--; }
            try { loan.close(); }
            finally { finishActorReceipt(receipt); }
        };
    }

    int peakDataWorkers() { return workers.getLargestPoolSize(); }

    int outstandingActorOperations(ActorRuntime.ActorId id) {
        // Called under ActorCell.lifecycleLock. NEVER acquire the AsyncNativeIo
        // monitor here: rejected Futures can deliver host callbacks while the
        // AsyncNativeIo monitor is held by the admitting actor.
        return actorOperations.getOrDefault(Objects.requireNonNull(id), 0);
    }

    boolean actorPhysicallyRetired(ActorRuntime.ActorId id) {
        // A failed native completion receipt can invalidate retirement even
        // after its count reaches zero. Quarantine all affected context heaps
        // until the physical failure has been independently reconciled.
        return incompleteReceipt == null && outstandingActorOperations(id) == 0;
    }

    void setActorLoanRetiredListener(Consumer<ActorRuntime.ActorId> callback) {
        actorLoanRetired = Objects.requireNonNull(callback);
    }

    private void incrementActorOperationLocked(ActorRuntime.ActorId id) {
        if (id != null) actorOperations.merge(id, 1, Integer::sum);
    }

    private ActorRuntime.ActorId decrementActorOperationLocked(ActorRuntime.ActorId id) {
        if (id == null) return null;
        AtomicBoolean finalLoan = new AtomicBoolean();
        AtomicBoolean underflow = new AtomicBoolean();
        actorOperations.compute(id, (ignored, count) -> {
            if (count == null || count <= 0) {
                underflow.set(true);
                return null;
            }
            if (count == 1) {
                finalLoan.set(true);
                return null;
            }
            return count - 1;
        });
        if (underflow.get()) recordIncomplete(new IllegalStateException(
                "actor native I/O operation receipt underflow"));
        return finalLoan.get() ? id : null;
    }

    private void notifyActorRetirement(ActorRuntime.ActorId id) {
        if (id != null) {
            try {
                actorLoanRetired.accept(id);
            } catch (RuntimeException | Error notifyFailure) {
                recordIncomplete(notifyFailure);
            }
        }
    }

    public AsyncNativeIo() { this(128); }

    AsyncNativeIo(int capacity) {
        this(capacity, Math.min(capacity, 32), capacity);
    }

    /** Bounded deterministic worker and queue configuration for test coverage. */
    AsyncNativeIo(int capacity, int workerCount, int queueSize) {
        if (capacity < 1 || workerCount < 1 || queueSize < 1
                || workerCount > capacity) {
            throw new IllegalArgumentException("invalid native I/O worker capacity");
        }
        this.capacity = capacity;
        workers = new ThreadPoolExecutor(workerCount, workerCount, 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queueSize),
                Thread.ofVirtual().name("ores-native-io-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        controlWorkers = new ThreadPoolExecutor(CONTROL_CAPACITY, CONTROL_CAPACITY, 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(CONTROL_CAPACITY),
                Thread.ofVirtual().name("ores-native-io-control-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        // A call into the kernel holds its thread, so this is not a virtual one.
        fileWorker = new ThreadPoolExecutor(1, 1, 1L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().name("atto-files").factory(),
                new ThreadPoolExecutor.AbortPolicy());
        fileWorker.allowCoreThreadTimeOut(true);
    }

    private boolean operationsRetiredLocked() {
        return pending.isEmpty() && controls.isEmpty() && files.isEmpty();
    }

    /** The caller has checked the permission. Each waiting task has at most one of these. */
    <T> OresFuture<T> submitFile(String operation, Callable<T> work) {
        return admit(operation, work, files, Integer.MAX_VALUE, fileWorker, null, null);
    }

    public <T> OresFuture<T> submit(OresContext context,
            RuntimePermissions.Permission permission, String operation, Callable<T> work) {
        context.requireCapability(permission.capability(), operation);
        return submit(operation, work);
    }

    public <T> OresFuture<T> submitClose(
            OresContext context, String operation, Callable<T> work) {
        context.requireCapability(IsolatePolicy.Capability.NETWORK, operation);
        return submitControl(operation, work);
    }

    <T> OresFuture<T> submitControl(String operation, Callable<T> work) {
        return admit(operation, work, controls, CONTROL_CAPACITY,
                controlWorkers, null, null);
    }

    /**
     * Host-only physical-retirement callback. Unlike an OresFuture terminal
     * callback, this runs AFTER all completion subscribers and the worker's
     * actor loan/operation have physically retired. Never call guest code.
     * A never-admitted/never-started CONTROL task has NO retirement receipt.
     */
    <T> OresFuture<T> submitControlWithRetirementHook(
            String operation, Callable<T> work, Runnable onPhysicallyRetired) {
        Objects.requireNonNull(onPhysicallyRetired);
        return admit(operation, work, controls, CONTROL_CAPACITY,
                controlWorkers, null, onPhysicallyRetired);
    }

    <T> OresFuture<T> submit(String operation, Callable<T> work) {
        return admit(operation, work, pending, capacity, workers, null, null);
    }

    /**
     * Host-only notification after admitted data work and its terminal
     * subscribers drain and its admission/actor accounting is retired.
     * Future completion alone does not release an admission slot.
     * Never invoke guest code; no receipt is issued for never-started work.
     */
    <T> OresFuture<T> submitWithRetirementHook(
            String operation, Callable<T> work, Runnable onPhysicallyRetired) {
        Objects.requireNonNull(onPhysicallyRetired);
        return admit(operation, work, pending, capacity,
                workers, null, onPhysicallyRetired);
    }


    /**
     * Internal physical I/O admission hook. The callback runs exactly once
     * only if the operation provably never entered its worker. It runs outside
     * the admission monitor, must be short and nonblocking, and NEVER reports
     * cancellation of work that started or may have written.
     */
    <T> OresFuture<T> submitWithNonStartHook(
            String operation, Callable<T> work, Runnable onNeverStarted) {
        Objects.requireNonNull(onNeverStarted);
        return admit(operation, work, pending, capacity,
                workers, onNeverStarted, null);
    }

    private <T> OresFuture<T> admit(String operation, Callable<T> work,
            Set<Operation<?>> admitted, int limit, ThreadPoolExecutor executor,
            Runnable onNeverStarted, Runnable onPhysicallyRetired) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(work);
        OresFuture<T> result = new OresFuture<>(() -> false, () -> { });
        RuntimeException rejected = null;
        ActorRuntime.ActorId lastRetired = null;
        Consumer<Throwable> physicalReceipt = null;
        // Actor lifecycle monitor must never be acquired under the I/O monitor.
        ActorRuntime runtime = physicalReceiptRuntime;
        if (admitted != controls && runtime != null && ActorRuntime.currentActorRuntime() == runtime) {
            try { physicalReceipt = runtime.enrollCurrentNativePhysicalOperation(); }
            catch (RuntimeException denied) { rejected = denied; }
        }
        synchronized (this) {
            if (rejected != null) {
                // Enrollment denied before publication; use normal non-start path.
            } else if (closed || admitted.size() >= limit) {
                CoreLog.record(CoreLog.Level.WARN, CoreLog.ASYNC_IO_REJECTED, 1L);
                rejected = new RejectedExecutionException(
                        closed ? "I/O context closed" : "I/O admission capacity exhausted");
            } else {
                Operation<T> op = new Operation<>(
                        operation, work, result, admitted,
                        ActorRuntime.currentActorId().orElse(null),
                        onNeverStarted, onPhysicallyRetired, physicalReceipt);
                admitted.add(op); // Reserve before publishing work to any executor.
                incrementActorOperationLocked(op.admittedActor);
                op.queuedAt = CorePerf.start();
                try {
                    executor.execute(op);
                } catch (RuntimeException failure) {
                    CoreLog.record(CoreLog.Level.ERROR, CoreLog.ASYNC_IO_REJECTED, 1L);
                    // An executor may enqueue/start a runnable and then throw.
                    // Only ADMITTED -> CANCELLED_BEFORE_START proves that no
                    // worker can still touch actor-owned state. If RUNNING
                    // already won the claim, the physical operation must own
                    // its Future, loan and final completion notification.
                    if (op.state.compareAndSet(
                            OperationState.ADMITTED, OperationState.CANCELLED_BEFORE_START)) {
                        admitted.remove(op);
                        lastRetired = decrementActorOperationLocked(op.admittedActor);
                        rejected = failure;
                    }
                }
            }
        }
        // Never invoke Future subscribers or actor-finalization callbacks
        // under the native I/O admission lock. Their callbacks may reenter
        // actor shutdown and would otherwise deadlock or expose a partial
        // receipt. A genuine post-entry submitter failure leaves the worker
        // solely responsible for this Future's physical completion.
        try {
            if (rejected != null) {
                // Rejection proves the operation never entered a worker.
                try {
                    notifyNeverStarted(onNeverStarted);
                } finally {
                    result.failFromRuntime(rejected);
                }
            }
        } catch (RuntimeException | Error notificationFailure) {
            recordIncomplete(notificationFailure);
            throw notificationFailure;
        } finally {
            notifyActorRetirement(lastRetired);
            if (rejected != null) finishActorReceipt(physicalReceipt);
        }
        return result;
    }

    private void notifyNeverStarted(Runnable callback) {
        if (callback == null) return;
        try {
            callback.run();
        } catch (RuntimeException | Error failure) {
            recordIncomplete(failure);
            throw failure;
        }
    }

    /** For post-seal registration failure: a retained handle is owned by
     * the quarantined I/O context and must not be closed by its creator. */
    synchronized boolean retainsRegisteredResource(AutoCloseable resource) {
        return resourceLoans.containsKey(resource);
    }

    private final class Operation<T> implements Runnable {
        private final String operation;
        private final Callable<T> work;
        private final OresFuture<T> completion;
        private final Set<Operation<?>> owner;
        private final ActorRuntime.ActorId admittedActor;
        private final Runnable onNeverStarted;
        private final Runnable onPhysicallyRetired;
        private final Consumer<Throwable> physicalReceipt;
        private final AtomicReference<OperationState> state =
                new AtomicReference<>(OperationState.ADMITTED);
        private long queuedAt;

        private Operation(String operation, Callable<T> work, OresFuture<T> completion,
                Set<Operation<?>> owner, ActorRuntime.ActorId admittedActor,
                Runnable onNeverStarted, Runnable onPhysicallyRetired,
                Consumer<Throwable> physicalReceipt) {
            this.physicalReceipt = physicalReceipt;
            this.operation = operation;
            this.work = work;
            this.completion = completion;
            this.owner = owner;
            this.admittedActor = admittedActor;
            this.onNeverStarted = onNeverStarted;
            this.onPhysicallyRetired = onPhysicallyRetired;
        }

        @Override public void run() {
            if (!state.compareAndSet(OperationState.ADMITTED, OperationState.RUNNING)) return;
            executingWorker.set(true);
            CorePerf.end(CorePerf.ASYNC_IO_QUEUE, queuedAt);
            long workPerf = CorePerf.start();
            T value = null;
            Throwable failure = null;
            try {
                if (admittedActor != null) currentOperationActor.set(admittedActor);
                value = work.call();
            } catch (Throwable caught) {
                failure = caught;
                CoreLog.record(CoreLog.Level.ERROR, CoreLog.ASYNC_IO_FAILED, 1L);
                SourceBoundaryTrace.record(caught, "native:io", operation, "I/O");
            } finally {
                currentOperationActor.remove();
                CorePerf.end(CorePerf.ASYNC_IO_WORK, workPerf);
            }

            state.set(OperationState.RETIRING);
            try {
                // close() must not settle a RUNNING Future while its native
                // operation still holds context resources. Settlement here
                // occurs after work.call(), on the physical owning worker.
                if (closed) completion.failFromRuntime(
                        new IllegalStateException("I/O context closed"));
                else if (failure != null) completion.failFromRuntime(failure);
                else completion.completeFromRuntime(value);
            } catch (RuntimeException | Error notificationFailure) {
                recordIncomplete(notificationFailure);
                throw notificationFailure;
            } finally {
                state.set(OperationState.RETIRED);
                ActorRuntime.ActorId retireActor;
                synchronized (AsyncNativeIo.this) {
                    owner.remove(this);
                    retireActor = decrementActorOperationLocked(admittedActor);
                    retireDeferredUnregisterLocked();
                    AsyncNativeIo.this.notifyAll();
                }
                // Retirement hooks still execute on this physical worker.
                // Keep the self-join fence armed through notification and settlement.
                try {
                    notifyActorRetirement(retireActor);
                    if (onPhysicallyRetired != null) {
                        try {
                            onPhysicallyRetired.run();
                        } catch (RuntimeException | Error callbackFailure) {
                            recordIncomplete(callbackFailure);
                            // An unverified callback must quarantine the context
                            // rather than convert a file close to an ACK.
                        }
                    }
                    // Keep the exact actor receipt through the existing native
                    // retirement hook, even after the old aggregate count is zero.
                    // No native work or actor-owned subscriber runs after this.
                    finishActorReceipt(physicalReceipt);
                } finally {
                    executingWorker.remove();
                }
            }
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (failure instanceof ThreadDeath fatal) throw fatal;
            if (failure instanceof LinkageError fatal) throw fatal;
        }

        private void cancelledBeforeStart(Throwable failure) {
            if (!state.compareAndSet(OperationState.ADMITTED,
                    OperationState.CANCELLED_BEFORE_START)) return;
            // Only the ADMITTED -> CANCELLED_BEFORE_START winner knows
            // a worker never began. A failed hook quarantines this context
            // (recordIncomplete) but must not strand the Future's settlement.
            try {
                notifyNeverStarted(onNeverStarted);
            } catch (RuntimeException | Error hookFailure) {
                // already recorded as incomplete
            }
            // A Future terminal subscriber may block indefinitely. Deliver
            // never-started cancellation from a detached host notification
            // carrier, never on the close() caller or CONTROL thread. At most
            // capacity + CONTROL_CAPACITY such notifications can be admitted.
            try {
                Thread.ofVirtual().name("ores-native-io-discard-").start(() -> {
                    // This detached notification is still an owner of the
                    // queued operation until its subscribers and receipt drain.
                    // It must not synchronously wait for its own removal.
                    executingWorker.set(true);
                    try {
                        try {
                            completion.failFromRuntime(failure);
                        } catch (RuntimeException | Error notificationFailure) {
                            recordIncomplete(notificationFailure);
                        } finally {
                            ActorRuntime.ActorId retireActor;
                            synchronized (AsyncNativeIo.this) {
                                owner.remove(this);
                                retireActor = decrementActorOperationLocked(admittedActor);
                                retireDeferredUnregisterLocked();
                                AsyncNativeIo.this.notifyAll();
                            }
                            notifyActorRetirement(retireActor);
                            finishActorReceipt(physicalReceipt);
                        }
                    } finally {
                        executingWorker.remove();
                    }
                });
            } catch (RuntimeException | Error startFailure) {
                // No notification occurred. Preserve this operation in owner
                // and quarantine the context rather than forging retirement.
                recordIncomplete(startFailure);
            }
        }
    }

    private synchronized void recordIncomplete(Throwable failure) {
        if (incompleteReceipt == null) incompleteReceipt = failure;
        else if (incompleteReceipt != failure) incompleteReceipt.addSuppressed(failure);
    }

    private void retireDeferredUnregisterLocked() {
        // Existing socket close/unregister may race another active read.
        // Keep the resource strongly reachable until every context loan ends.
        if (operationsRetiredLocked()) {
            deferredUnregister.removeIf(resource -> {
                ResourceLeaseState state = resourceLoans.get(resource);
                return state == null || state.active == 0;
            });
        }
    }

    private ActorRuntime.ActorId currentOwnerActor() {
        ActorRuntime.ActorId id = currentOperationActor.get();
        return id != null ? id : ActorRuntime.currentActorId().orElse(null);
    }

    synchronized void register(AutoCloseable resource) throws Exception {
        Objects.requireNonNull(resource);
        if (resourceLoans.containsKey(resource)) {
            throw new IllegalStateException(
                    "duplicate registration or stale native resource generation");
        }
        if (closed) {
            if (resourcesRetired) {
                // The full worker and resource join already completed.
                // There is no remaining physical owner capable of sweeping
                // newly added handles. Reject the transfer outright: the
                // caller still owns this unregistered resource and must close
                // it. Never add it to an already-retired context.
                throw new IllegalStateException(
                        "I/O context fully retired; caller retains resource ownership");
            }
            // A RUNNING connect may create a resource after close() sealed
            // admission. Closing it on this worker/monitor would release a
            // native handle before all context loans have exited. Retain it
            // for the post-join resource sweep and reject publication.
            resources.add(resource);
            resourceLoans.put(resource, new ResourceLeaseState(
                    nextResourceGeneration.incrementAndGet(), resource,
                    currentOwnerActor()));
            throw new IllegalStateException("I/O context closed");
        }
        resources.add(resource);
        resourceLoans.put(resource, new ResourceLeaseState(
                nextResourceGeneration.incrementAndGet(), resource,
                currentOwnerActor()));
    }

    /**
     * Did registration transfer physical resource ownership to this context?
     * A shutdown racing registration can retain the resource for the deferred
     * post-join sweep, but a fully retired context rejects without taking it.
     * Callers must close a rejected resource only when this is false.
     */
    synchronized boolean ownsResource(AutoCloseable resource) {
        return resourceLoans.containsKey(Objects.requireNonNull(resource));
    }

    synchronized void unregister(AutoCloseable resource) {
        ResourceLeaseState state = resourceLoans.get(resource);
        if (state == null || state.unregistered) return;
        state.unregistered = true;
        resources.remove(resource);
        if (state.active != 0) {
            deferredUnregister.add(resource);
        } else {
            resourceLoans.remove(resource);
        }
    }

    private void reportDiscarded(List<Runnable> discarded) {
        Throwable callbackFailure = null;
        for (Runnable runnable : discarded) {
            try {
                if (!(runnable instanceof AsyncNativeIo.Operation<?> op)) {
                    throw new IllegalStateException("untracked native I/O queue entry discarded");
                }
                op.cancelledBeforeStart(new RejectedExecutionException(
                        "I/O worker cancelled before start by context close"));
            } catch (RuntimeException | Error failure) {
                if (callbackFailure == null) callbackFailure = failure;
                else if (callbackFailure != failure) callbackFailure.addSuppressed(failure);
            }
        }
        if (callbackFailure != null) recordIncomplete(callbackFailure);
    }

    /** Closing one of these ends an operation that is still waiting on it. */
    private static boolean isBlockingTransport(AutoCloseable resource) {
        return resource instanceof java.net.Socket || resource instanceof java.net.ServerSocket
                || resource instanceof java.nio.channels.AsynchronousSocketChannel;
    }

    /**
     * Phase one: seal admissions and revoke transport handles to unblock
     * outstanding reads. A Socket.close() here is ONLY a wakeup request; no
     * resource lease, callback receipt or actor arena may be reclaimed here.
     *
     * The phase can be requested separately from close()/retire() and is
     * idempotent. Generic AutoCloseables are NOT forcibly closed while active
     * because arbitrary close callbacks may free memory prematurely.
     */
    void requestShutdown() {
        synchronized (shutdownLock) {
            final boolean first;
            final Set<AutoCloseable> transportWakeups =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            synchronized (this) {
                first = !closed;
                closed = true;
                if (first) {
                    for (AutoCloseable resource : resources) {
                        if (isBlockingTransport(resource)) transportWakeups.add(resource);
                    }
                    for (AutoCloseable resource : deferredUnregister) {
                        if (isBlockingTransport(resource)) transportWakeups.add(resource);
                    }
                }
            }
            if (!first) return;
            reportDiscarded(workers.shutdownNow());
            reportDiscarded(controlWorkers.shutdownNow());
            reportDiscarded(fileWorker.shutdownNow());
            for (AutoCloseable transport : transportWakeups) {
                try {
                    // Wake blocking read/accept only. Resource loans and the
                    // post-join sweep remain the physical retirement proof.
                    transport.close();
                } catch (Exception wakeFailure) {
                    recordIncomplete(wakeFailure);
                }
            }
        }
    }

    @Override public void close() {
        if (Boolean.TRUE.equals(executingWorker.get())) {
            throw new IllegalStateException(
                    "native I/O worker cannot join its own physical retirement");
        }
        synchronized (shutdownLock) {
            // Java monitors are reentrant: an AutoCloseable callback can
            // recursively enter close() on this SAME thread while it is still
            // in the post-join resource sweep. Without this guard the same
            // resource is closed again (possibly until stack overflow).
            // Fail closed before changing resource ownership; outer close()
            // keeps an uncaught failure quarantined and retryable.
            if (resourceCloseActive) {
                throw new IllegalStateException(
                        "native I/O resource close cannot recursively close its context");
            }
            QUARANTINED_IO.add(this);
            requestShutdown();

            long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
            boolean interrupted = false;
            boolean joined = false;
            try {
                long wait = Math.max(0L, deadline - System.nanoTime());
                boolean dataDone = workers.awaitTermination(wait, TimeUnit.NANOSECONDS);
                wait = Math.max(0L, deadline - System.nanoTime());
                boolean controlDone = controlWorkers.awaitTermination(wait, TimeUnit.NANOSECONDS);
                wait = Math.max(0L, deadline - System.nanoTime());
                boolean filesDone = fileWorker.awaitTermination(wait, TimeUnit.NANOSECONDS);
                if (dataDone && controlDone && filesDone) {
                    synchronized (this) {
                        // shutdownNow() may have produced bounded independent
                        // never-started notification tasks. Those also own
                        // physical callback receipts until their last terminal
                        // subscriber has returned. Wait only to the deadline.
                        while ((!operationsRetiredLocked()
                                || resourceLoans.values().stream().anyMatch(x -> x.active != 0))
                                && incompleteReceipt == null) {
                            wait = deadline - System.nanoTime();
                            if (wait <= 0) break;
                            TimeUnit.NANOSECONDS.timedWait(this, wait);
                        }
                        joined = operationsRetiredLocked()
                                && resourceLoans.values().stream().noneMatch(x -> x.active != 0)
                                && incompleteReceipt == null;
                    }
                }
            } catch (InterruptedException failure) {
                interrupted = true;
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (!joined) {
                // NEVER clear resource ownership, settle running Futures, or
                // publish successful retirement when a physical worker is live.
                throw new IllegalStateException(
                        "native I/O context physical cleanup incomplete; resources quarantined",
                        incompleteReceipt);
            }

            List<AutoCloseable> closing;
            synchronized (this) {
                if (resourcesRetired) {
                    QUARANTINED_IO.remove(this);
                    return;
                }
                closing = new ArrayList<>(resources);
            }
            Throwable closeFailure = null;
            resourceCloseActive = true;
            try {
                for (AutoCloseable resource : closing) {
                    try {
                        resource.close();
                        synchronized (this) { resources.remove(resource); }
                    } catch (Exception failure) {
                        if (closeFailure == null) closeFailure = failure;
                        else if (closeFailure != failure) closeFailure.addSuppressed(failure);
                    }
                }
            } finally {
                // Even a faulty or throwing resource callback cannot leave
                // the reentrancy fence permanently armed. Failed resources
                // remain owned and may be closed on a later explicit retry.
                resourceCloseActive = false;
            }
            synchronized (this) {
                if (!resources.isEmpty()) {
                    // A resource-close callback (or a concurrent late
                    // connector) can register another handle AFTER the
                    // closing snapshot. register() retains this late handle
                    // and rejects publication, but its caller can catch the
                    // rejection. Never remove the context from quarantine or
                    // report clean close while that new resource remains.
                    IllegalStateException retained = new IllegalStateException(
                            "native I/O resources remain after post-join close sweep");
                    if (closeFailure == null) closeFailure = retained;
                    else closeFailure.addSuppressed(retained);
                } else if (closeFailure == null) {
                    resourcesRetired = true;
                }
            }
            if (closeFailure != null) {
                throw new IllegalStateException(
                        "native I/O resource close failed; context quarantined",
                        closeFailure);
            }
            QUARANTINED_IO.remove(this);
        }
    }
}
