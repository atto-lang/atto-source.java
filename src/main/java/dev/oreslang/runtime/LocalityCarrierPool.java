package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Fixed carrier pool with soft continuation locality
 * (contract {@code CONTINUATION_LOCALITY_V1}, rule 5).
 *
 * <p>Each carrier owns a small local queue; there is also one shared FIFO
 * injection queue. A task submitted with a preferred carrier (the carrier that
 * last ran that logical task) goes to that carrier's local queue while the
 * queue holds fewer than {@code localSlack} entries; otherwise it goes to the
 * shared queue. Nothing about this is a physical CPU binding.</p>
 *
 * <p>The preference is bounded in time. An idle carrier may steal another
 * carrier's local entry once that entry has waited {@code graceNanos}, so an
 * awaiting task never reserves a busy carrier while another carrier sits
 * idle for longer than the grace. With a grace of zero, entries are stealable
 * immediately and the pool behaves as a plain work-stealing pool.</p>
 *
 * <p>Producer and completion threads only enqueue. A task never runs inline
 * on the submitting thread. Queued work is bounded by {@code queueCapacity};
 * running tasks do not count against it, matching the bounded
 * {@code ThreadPoolExecutor} queues this replaces.</p>
 *
 * <p>A carrier checks the shared queue before its own local queue every
 * {@value #SHARED_CHECK_INTERVAL} dequeues, so a carrier that keeps
 * re-queueing work for itself cannot starve shared submissions.</p>
 */
final class LocalityCarrierPool extends AbstractExecutorService {
    /** Bounded host polling performed by an ordinary carrier between turns. */
    interface CarrierPoller {
        boolean hasWork();
        void poll(boolean mayWait);
        void wake();
    }
    /** Runtime-owned wrapper with a non-guest retirement path on queue discard. */
    interface DiscardableTurn extends Runnable {
        void discard();
    }

    /**
     * A short transport step: nonblocking socket calls and publication, never
     * guest code and never a wait. The carrier that polled for it may run it
     * before it gives up polling.
     */
    interface TransportTurn extends DiscardableTurn { }

    /** Transport steps one carrier runs by itself before it wakes another one to poll. */
    private static final int MAX_INLINE_TRANSPORT = 64;
    /** With more steps than this from one poll, a second carrier helps. */
    private static final int TRANSPORT_BACKLOG = 8;

    private static void retireDiscarded(Runnable task) {
        if (task instanceof DiscardableTurn turn) {
            try {
                turn.discard();
            } catch (Throwable failure) {
                // A bad retirement callback must not strand other queue debt.
                Thread thread = Thread.currentThread();
                try {
                    var handler = thread.getUncaughtExceptionHandler();
                    if (handler != null) handler.uncaughtException(thread, failure);
                } catch (Throwable ignored) {
                    // Keep draining the remaining accepted wrappers.
                }
            }
        }
    }

    /** No carrier preference: the task goes to the shared queue. */
    static final int NO_PREFERENCE = -1;
    static final int DEFAULT_LOCAL_SLACK = 2;
    static final long DEFAULT_GRACE_NANOS = TimeUnit.MICROSECONDS.toNanos(
            boundedGraceMicros(Long.getLong("ores.scheduler.locality.grace-micros", 50L)));
    static final int SHARED_CHECK_INTERVAL = 61;

    private static final int RUNNING = 0;
    private static final int SHUTDOWN = 1;
    private static final int STOP = 2;
    private static final long MAX_GRACE_MICROS = 10_000L;

    private static final ThreadLocal<Worker> CURRENT = new ThreadLocal<>();

    private static long boundedGraceMicros(long micros) {
        if (micros < 0 || micros > MAX_GRACE_MICROS) {
            throw new IllegalArgumentException(
                    "ores.scheduler.locality.grace-micros must be in [0," + MAX_GRACE_MICROS + "]");
        }
        return micros;
    }

    /** Placement and dequeue counters, for tests and observation only. */
    record Stats(long preferredPlacements, long sharedPlacements,
                 long localRuns, long sharedRuns, long steals) { }

    private final Worker[] workers;
    private final ThreadFactory factory;
    private final ConcurrentLinkedQueue<Entry> shared = new ConcurrentLinkedQueue<>();
    /** Global submission order across the shared queue and every local deque. */
    private final java.util.concurrent.atomic.AtomicLong submissions = new java.util.concurrent.atomic.AtomicLong();
    private final Semaphore queueSlots;
    private final long graceNanos;
    private final int localSlack;
    private final AtomicInteger runState = new AtomicInteger(RUNNING);
    private final AtomicInteger parkedCount = new AtomicInteger();
    private final AtomicInteger wakeCursor = new AtomicInteger();
    private final AtomicInteger liveWorkers = new AtomicInteger();
    private final AtomicBoolean polling = new AtomicBoolean();
    private volatile CarrierPoller poller;
    JavaPoolReceipt.Pool receipt;
    private final CountDownLatch terminated;
    // The carrier latch alone does not fence shutdownNow's host retirement callbacks.
    private final CountDownLatch fullyTerminated = new CountDownLatch(1);
    private final Object startLock = new Object();
    // Serializes admission publication, stop transitions and exit handoff.
    // Never hold this lock while running tasks, starting threads or waiting for termination.
    private final Object admissionLock = new Object();
    // Guarded by admissionLock: no accepted work before all carriers start.
    private boolean admissionReady;
    // Guarded by admissionLock; register before publishing STOP, never hold it during callbacks.
    private long activeStopDrains;
    private boolean stopDrainFailed;
    private boolean startClosed;
    private int startedWorkers;

    private final LongAdder preferredPlacements = new LongAdder();
    private final LongAdder sharedPlacements = new LongAdder();
    private final LongAdder localRuns = new LongAdder();
    private final LongAdder sharedRuns = new LongAdder();
    private final LongAdder steals = new LongAdder();

    LocalityCarrierPool(int carriers, int queueCapacity, ThreadFactory factory) {
        this(carriers, queueCapacity, factory, DEFAULT_GRACE_NANOS, DEFAULT_LOCAL_SLACK);
    }

    LocalityCarrierPool(int carriers, int queueCapacity, ThreadFactory factory,
                        long graceNanos, int localSlack) {
        if (carriers < 1) throw new IllegalArgumentException("carrier count must be positive");
        if (queueCapacity < 1) throw new IllegalArgumentException("queue capacity must be positive");
        if (graceNanos < 0) throw new IllegalArgumentException("grace must be non-negative");
        if (localSlack < 1) throw new IllegalArgumentException("local slack must be positive");
        this.factory = Objects.requireNonNull(factory, "factory");
        this.queueSlots = new Semaphore(queueCapacity);
        this.graceNanos = graceNanos;
        this.localSlack = localSlack;
        this.workers = new Worker[carriers];
        for (int i = 0; i < carriers; i++) workers[i] = new Worker(i);
        this.terminated = new CountDownLatch(carriers);
    }

    /**
     * Start every carrier. Returns the number started by this call. If any
     * carrier fails to start, the pool is stopped and the failure rethrown.
     * Submission is rejected until every carrier has started successfully.
     */
    int prestartAll() {
        synchronized (startLock) {
            if (startClosed) {
                if (runState.get() != RUNNING) throw new RejectedExecutionException("carrier pool is shut down");
                return 0;
            }
            int before = startedWorkers;
            try {
                for (Worker worker : workers) {
                    Thread thread = factory.newThread(worker);
                    if (thread == null) throw new IllegalStateException("carrier thread factory returned null");
                    worker.thread = thread;
                    liveWorkers.incrementAndGet();
                    startedWorkers++;
                    try {
                        thread.start();
                    } catch (RuntimeException | Error failure) {
                        liveWorkers.decrementAndGet();
                        startedWorkers--;
                        worker.thread = null;
                        throw failure;
                    }
                }
            } catch (RuntimeException | Error failure) {
                startClosed = true;
                synchronized (admissionLock) {
                    runState.set(STOP);
                }
                for (int i = startedWorkers; i < workers.length; i++) terminated.countDown();
                tryCompleteTermination();
                wakeAll(true);
                throw failure;
            }
            startClosed = true;
            synchronized (admissionLock) {
                if (runState.get() != RUNNING) {
                    throw new RejectedExecutionException("carrier pool shut down during startup");
                }
                admissionReady = true;
            }
            return startedWorkers - before;
        }
    }

    int carrierCount() {
        return workers.length;
    }

    void installPoller(CarrierPoller newPoller) {
        Objects.requireNonNull(newPoller, "poller");
        synchronized (startLock) {
            if (startClosed || poller != null) throw new IllegalStateException("carrier poller already started or installed");
            poller = newPoller;
        }
    }

    /** Notify a carrier after publishing a readiness command. */
    void signalPoller() {
        wakePoller();
        wakeIdle(null);
    }

    private void wakePoller() {
        CarrierPoller current = poller;
        if (current != null && polling.get()) current.wake();
    }

    private boolean pollReady(Worker self, boolean mayWait) {
        CarrierPoller current = poller;
        if (current == null || !current.hasWork() || !polling.compareAndSet(false, true)) return false;
        try {
            // Work may have been published between acquiring the polling
            // lease and entering the selector. Never block past a queued turn.
            if (receipt != null) JavaPoolReceipt.poll();
            self.polls = true;
            current.poll(mayWait && !hasQueued());
            return true;
        } finally {
            self.polls = false;
            polling.set(false);
            // This carrier runs the work it published. Others help with the rest.
            int others = self.published - 1;
            int steps = self.transport;
            self.published = self.transport = 0;
            if (others >= 0 && steps == others + 1) others = steps > TRANSPORT_BACKLOG ? 1 : 0;
            for (; others > 0 && wakeIdle(self); others--) { }
        }
    }

    private boolean hasQueued() {
        if (!shared.isEmpty()) return true;
        for (Worker worker : workers) if (!worker.local.isEmpty()) return true;
        return false;
    }

    /** Carriers started and not yet exited. */
    int liveCarriers() {
        return liveWorkers.get();
    }

    /** The calling thread's carrier slot in this pool, or {@link #NO_PREFERENCE}. */
    int currentSlot() {
        Worker worker = CURRENT.get();
        return worker != null && worker.pool() == this ? worker.slot : NO_PREFERENCE;
    }

    long graceNanos() {
        return graceNanos;
    }

    Stats stats() {
        return new Stats(preferredPlacements.sum(), sharedPlacements.sum(),
                localRuns.sum(), sharedRuns.sum(), steals.sum());
    }

    @Override
    public void execute(Runnable task) {
        executeNear(task, NO_PREFERENCE);
    }

    /**
     * Enqueue {@code task}, preferring carrier {@code preferred} when it is a
     * valid slot whose local queue is within the slack. An out-of-range
     * preference only forfeits locality.
     */
    void executeNear(Runnable task, int preferred) {
        Objects.requireNonNull(task, "task");
        if (runState.get() != RUNNING) {
            if (receipt != null) receipt.reject();
            throw new RejectedExecutionException("carrier pool is shut down");
        }
        Worker placed = null;
        synchronized (admissionLock) {
            // A successful admission must be published before either shutdown
            // transition can make workers exit or the stop caller drain queues.
            if (runState.get() != RUNNING) {
                if (receipt != null) receipt.reject();
                throw new RejectedExecutionException("carrier pool is shut down");
            }
            if (!admissionReady) {
                if (receipt != null) receipt.reject();
                throw new RejectedExecutionException("carrier pool not started");
            }
            if (!queueSlots.tryAcquire()) {
                if (receipt != null) receipt.reject();
                throw new RejectedExecutionException("carrier pool queue is full");
            }
            if (receipt != null) receipt.admit();
            Worker home = preferred >= 0 && preferred < workers.length ? workers[preferred] : null;
            if (home != null && graceNanos > 0 && home.thread != null && !home.exited) {
                if (home.localSize.incrementAndGet() <= localSlack) {
                    home.local.offerLast(new Entry(task, System.nanoTime(), submissions.incrementAndGet()));
                    preferredPlacements.increment();
                    placed = home;
                } else {
                    home.localSize.decrementAndGet();
                }
            }
            if (placed == null) {
                shared.offer(new Entry(task, System.nanoTime(), submissions.incrementAndGet()));
                sharedPlacements.increment();
            }
        }
        // Wakes are intentionally outside the admission critical section.
        Worker self = CURRENT.get();
        if (self != null && self.pool() == this && self.polls) {
            // The poll ends before this carrier looks for work, and wakes helpers then.
            self.published++;
            if (task instanceof TransportTurn) self.transport++;
            if (placed != null) placed.claimAndUnpark();
            return;
        }
        if (placed != null) {
            placed.claimAndUnpark();
            wakeIdle(placed);
            wakePoller();
        } else if (!wakeIdle(null)) wakePoller();
    }

    // One coalesced retry deadline for line sources without selectable fds.
    // The carrier that reaches it resumes waiters via the scheduler. No clock
    // worker, per-line timer task, or producer-side guest continuation.
    private record InputTick(long due, OresFuture<Void> signal) {}
    private volatile InputTick inputTick;

    OresFuture<Void> nextInputTick() {
        InputTick tick;
        synchronized (admissionLock) {
            if (runState.get() != RUNNING) throw new RejectedExecutionException("carrier pool is shut down");
            if (inputTick != null) return inputTick.signal();
            tick = new InputTick(System.nanoTime() + 2_000_000L, new OresFuture<>(() -> false, () -> {}));
            inputTick = tick;
        }
        wakeIdle(null);
        return tick.signal();
    }

    private void fireInputTick(boolean stop) {
        InputTick tick = inputTick;
        if (tick == null || !stop && tick.due() - System.nanoTime() > 0) return;
        synchronized (admissionLock) {
            if (inputTick != tick) return;
            inputTick = null;
        }
        if (stop) tick.signal().failFromRuntime(new RejectedExecutionException("input poll stopped"));
        else tick.signal().completeFromRuntime(null);
    }

    /**
     * Wake one sleeping carrier, and a different one for each call. Claiming the
     * carrier matters: a thread that was just unparked has not run yet, so a
     * flag only it can clear would let two submissions wake the same carrier
     * and leave the second task queued beside a sleeping one.
     */
    private boolean wakeIdle(Worker skip) {
        if (parkedCount.get() == 0) return false;
        int n = workers.length;
        int start = Math.floorMod(wakeCursor.getAndIncrement(), n);
        for (int k = 0; k < n; k++) {
            Worker candidate = workers[(start + k) % n];
            if (candidate != skip && candidate.claimAndUnpark()) return true;
        }
        return false;
    }

    private void wakeAll(boolean interrupt) {
        wakePoller();
        for (Worker worker : workers) {
            Thread thread = worker.thread;
            if (thread == null) continue;
            if (interrupt) thread.interrupt();
            LockSupport.unpark(thread);
        }
    }

    @Override
    public void shutdown() {
        synchronized (admissionLock) {
            runState.compareAndSet(RUNNING, SHUTDOWN);
        }
        fireInputTick(true);
        closeStartWithoutCarriers();
        tryCompleteTermination();
        wakeAll(false);
    }

    @Override
    public List<Runnable> shutdownNow() {
        synchronized (admissionLock) {
            if (fullyTerminated.getCount() == 0) return new ArrayList<>();
            activeStopDrains = Math.incrementExact(activeStopDrains);
            runState.set(STOP);
        }
        boolean completed = false;
        try {
            fireInputTick(true);
            // No producer can publish or exiting worker transfer after STOP.
            // Each stop caller exclusively owns its physically removed entries.
            closeStartWithoutCarriers();
            List<Runnable> drained = new ArrayList<>();
            for (Entry entry; (entry = shared.poll()) != null; ) {
                queueSlots.release();
                drained.add(entry.task);
            }
            for (Worker worker : workers) {
                for (Entry entry; (entry = worker.local.pollFirst()) != null; ) {
                    worker.localSize.decrementAndGet();
                    queueSlots.release();
                    drained.add(entry.task);
                }
            }
            wakeAll(true);
            if (receipt != null) receipt.abandon(drained.size());
            // Never hold admissionLock while invoking a host retirement callback.
            for (Runnable task : drained) retireDiscarded(task);
            completed = true;
            return drained;
        } finally {
            synchronized (admissionLock) {
                activeStopDrains--;
                // If a fatal failure interrupted drain bookkeeping, never publish a
                // false terminal receipt. Callback exceptions handled by retireDiscarded
                // remain its existing best-effort retirement policy.
                if (!completed) stopDrainFailed = true;
                tryCompleteTerminationLocked();
            }
        }
    }

    private void tryCompleteTermination() {
        synchronized (admissionLock) {
            tryCompleteTerminationLocked();
        }
    }

    // With all carriers exited and drain callers finished, no remaining queue
    // removal or callback can be in flight; admission is already closed.
    private void tryCompleteTerminationLocked() {
        if (runState.get() == RUNNING || terminated.getCount() != 0
                || activeStopDrains != 0 || stopDrainFailed || !shared.isEmpty()) return;
        for (Worker worker : workers) if (!worker.local.isEmpty()) return;
        fullyTerminated.countDown();
    }

    private void closeStartWithoutCarriers() {
        synchronized (startLock) {
            if (startClosed) return;
            startClosed = true;
            for (int i = 0; i < workers.length; i++) terminated.countDown();
        }
    }

    @Override
    public boolean isShutdown() {
        return runState.get() != RUNNING;
    }

    @Override
    public boolean isTerminated() {
        return fullyTerminated.getCount() == 0;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return fullyTerminated.await(timeout, unit);
    }

    private static final class Entry {
        final Runnable task;
        final long enqueuedNanos;
        /** Global submission sequence: lower is older. */
        final long sequence;

        Entry(Runnable task, long enqueuedNanos, long sequence) {
            this.task = task;
            this.enqueuedNanos = enqueuedNanos;
            this.sequence = sequence;
        }
    }

    private final class Worker implements Runnable {
        final int slot;
        final ConcurrentLinkedDeque<Entry> local = new ConcurrentLinkedDeque<>();
        /** Reservations for {@link #local}; at least its size, never far above. */
        final AtomicInteger localSize = new AtomicInteger();
        volatile Thread thread;
        /** Set by this carrier before it sleeps; cleared by it or by the one waker that claims it. */
        final AtomicBoolean parked = new AtomicBoolean();
        volatile boolean exited;
        private int tick;
        /** This carrier found nothing to do since its last task. Only it reads this. */
        private boolean searching;
        /** This carrier holds the polling lease. Only it reads or writes these. */
        private boolean polls;
        private int published, transport, inline;

        Worker(int slot) {
            this.slot = slot;
        }

        LocalityCarrierPool pool() {
            return LocalityCarrierPool.this;
        }

        /** True when this call, and no other, woke the sleeping carrier. */
        boolean claimAndUnpark() {
            if (!parked.get() || !parked.compareAndSet(true, false)) return false;
            LockSupport.unpark(thread);
            return true;
        }

        /**
         * A sleeping carrier may be the only one waiting for a young local task,
         * an input deadline or the selector. When it is woken for a task of its
         * own, hand that watch to another sleeping carrier, since the task may
         * run for a long time.
         */
        private void handOverWatch() {
            searching = false;
            inline = 0;
            if (parkedCount.get() == 0) return;
            CarrierPoller current = poller;
            if (hasQueued() || inputTick != null
                    || current != null && current.hasWork() && !polling.get()) wakeIdle(this);
        }

        @Override
        public void run() {
            CURRENT.set(this);
            if (receipt != null) receipt.register();
            try {
                while (true) {
                    if (runState.get() == STOP) break;
                    if (inputTick != null) fireInputTick(false);
                    Runnable task = next();
                    if (task == null) {
                        searching = true;
                        inline = 0;
                        if (runState.get() != RUNNING && !hasAnyQueued()) break;
                        if (pollReady(this, !hasAnyQueued())) continue;
                        idle();
                        continue;
                    }
                    if (searching) {
                        if (task instanceof TransportTurn && ++inline <= MAX_INLINE_TRANSPORT) { }
                        else handOverWatch();
                    }
                    if (runState.get() != STOP) Thread.interrupted();
                    if (receipt != null) receipt.enter();
                    try {
                        task.run();
                    } catch (Throwable failure) {
                        if (receipt != null) receipt.fault();
                        report(failure);
                    } finally { if (receipt != null) receipt.leave(); }
                    if (tick == 0 && runState.get() == RUNNING) pollReady(this, false);
                }
            } finally {
                synchronized (admissionLock) {
                    exited = true;
                    // STOP entries belong to shutdownNow, not to a departing worker.
                    // In particular, never poll and silently discard accepted work.
                    // Handoff before STOP is serialized with its state transition.
                    if (runState.get() != STOP) {
                        for (Entry entry; (entry = local.pollFirst()) != null; ) {
                            localSize.decrementAndGet();
                            shared.offer(entry); // preserves the queue permit and submission order
                        }
                    }
                }
                if (receipt != null) receipt.retire();
                CURRENT.remove();
                liveWorkers.decrementAndGet();
                terminated.countDown();
                tryCompleteTermination();
                wakeAll(false);
            }
        }

        private void report(Throwable failure) {
            Thread current = Thread.currentThread();
            Thread.UncaughtExceptionHandler handler = current.getUncaughtExceptionHandler();
            try {
                if (handler != null) handler.uncaughtException(current, failure);
            } catch (Throwable ignored) {
                // A broken handler must not take the carrier down.
            }
        }

        private Runnable next() {
            if (++tick == SHARED_CHECK_INTERVAL) {
                tick = 0;
                Runnable fromShared = pollShared();
                if (fromShared != null) return fromShared;
            }
            // Serve in submission order: locality decides WHICH carrier runs a
            // continuation, never that it overtakes older work. Without this, a
            // few tasks re-entering their local deques get about 61x the turns
            // of everything in the shared queue, and fresh CONTROL work (a new
            // root task, a Mailman dispatch) waits ~61 turns per older item.
            Entry head = local.peekFirst();
            Entry oldestShared = shared.peek();
            if (oldestShared != null && (head == null || oldestShared.sequence < head.sequence)) {
                Runnable fromShared = pollShared();
                if (fromShared != null) return fromShared;
            }
            Entry own = local.pollFirst();
            if (own != null) {
                localSize.decrementAndGet();
                queueSlots.release();
                localRuns.increment();
                return own.task;
            }
            Runnable fromShared = pollShared();
            if (fromShared != null) return fromShared;
            return steal();
        }

        private Runnable pollShared() {
            Entry entry = shared.poll();
            if (entry == null) return null;
            queueSlots.release();
            sharedRuns.increment();
            return entry.task;
        }

        private Runnable steal() {
            boolean ignoreGrace = runState.get() != RUNNING;
            long now = System.nanoTime();
            int n = workers.length;
            for (int k = 1; k < n; k++) {
                Worker victim = workers[(slot + k) % n];
                Entry head = victim.local.peekFirst();
                if (head == null) continue;
                if (!ignoreGrace && !victim.exited && now - head.enqueuedNanos < graceNanos) continue;
                if (victim.local.removeFirstOccurrence(head)) {
                    victim.localSize.decrementAndGet();
                    queueSlots.release();
                    steals.increment();
                    return head.task;
                }
            }
            return null;
        }

        /**
         * Nanos until the earliest young local entry elsewhere becomes
         * stealable; 0 when there is none; negative when work is ready now.
         */
        private long readyIn() {
            if (!local.isEmpty() || !shared.isEmpty()) return -1;
            long now = System.nanoTime();
            long soonest = 0;
            for (Worker other : workers) {
                if (other == this) continue;
                Entry head = other.local.peekFirst();
                if (head == null) continue;
                long remaining = graceNanos - (now - head.enqueuedNanos);
                if (remaining <= 0 || other.exited || runState.get() != RUNNING) return -1;
                if (soonest == 0 || remaining < soonest) soonest = remaining;
            }
            return soonest;
        }

        private boolean hasAnyQueued() {
            return hasQueued();
        }

        private void idle() {
            parked.set(true);
            parkedCount.incrementAndGet();
            try {
                long wait = readyIn();
                if (wait < 0) return;
                InputTick tick = inputTick;
                if (tick != null) {
                    long remaining = tick.due() - System.nanoTime();
                    if (remaining <= 0) return;
                    if (wait == 0 || remaining < wait) wait = remaining;
                }
                if (runState.get() != RUNNING) return;
                CarrierPoller current = poller;
                if (current != null && current.hasWork() && !polling.get()) return;
                // A pending interrupt makes park return at once; while the
                // pool runs, an interrupt left by a task must not cause a spin.
                Thread.interrupted();
                if (wait == 0) LockSupport.park(this);
                else LockSupport.parkNanos(this, wait);
            } finally {
                parked.set(false);
                parkedCount.decrementAndGet();
            }
        }
    }
}
