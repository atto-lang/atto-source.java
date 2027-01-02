package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Stable actor lanes. CPU binding, when requested, is mandatory rather than a hint.
 *
 * <p>With {@code demandGrowth} (the runtime's default lane mode), lane
 * carriers start lazily: none exist until the first actor is admitted, which
 * starts lane 0. New actors are placed on already-started lanes, and another
 * lane starts only when a turn is dispatched while every started lane is busy.
 * Spawning idle actors therefore never adds carriers; runnable work does, up
 * to {@code parallelism}. Explicit CPU binding keeps strict placement and
 * starts each pinned lane when its first actor is admitted.</p>
 *
 * <p>Per-lane counters are stored as padded columns (one counter per cache
 * line) so carriers on different lanes do not false-share on dispatch.</p>
 */
final class ActorAffinityDispatcher extends AbstractExecutorService {
    /** Ints per padded slot: 32 * 4 bytes = 128 bytes, one Apple/ARM64 cache line. */
    private static final int PAD = 32;

    private final List<ExecutorService> lanes;
    private final int[] cpus;
    private final boolean demandGrowth;
    private final Semaphore queueSlots;
    /** Turns admitted to a lane but not yet entered; column indexed lane * PAD. */
    private final AtomicIntegerArray queuedByLane;
    /** Turns currently executing on a lane, wherever they were queued. */
    private final AtomicIntegerArray runningByLane;
    /** Steal probes queued or waiting on a lane; at most one per lane. */
    private final AtomicIntegerArray probesByLane;
    /** The carrier waiting out a probe's grace on each lane, or null. */
    private final AtomicReferenceArray<Thread> probeWaiters;
    /**
     * How long a turn queued behind a busy lane waits for its home carrier
     * before an idle soft lane may take it; negative disables idle stealing.
     */
    private final long stealGraceNanos;
    private final AtomicLong steals = new AtomicLong();
    private final AtomicInteger stealProbeSeed = new AtomicInteger();
    private final AtomicInteger localityProbeSeed = new AtomicInteger();
    private final AtomicInteger globalProbeSeed = new AtomicInteger();
    // Immutable host observation, not a CPU binding or guest grant.
    private volatile CarrierTopologyPlan localityPlan;

    /** Host-only publication. A stale-size snapshot falls back to the old
     * rotating path; no topology can enable stealing on pinned lanes. */
    void publishLocalitySnapshot(CarrierTopologyPlan.Location[] snapshot) {
        Objects.requireNonNull(snapshot);
        if (snapshot.length < 1 || snapshot.length > 512 || snapshot.length > lanes.size())
            throw new IllegalArgumentException("invalid locality snapshot size");
        if (cpus.length != 0) throw new IllegalStateException("pinned lanes cannot install soft locality");
        localityPlan = new CarrierTopologyPlan(snapshot);
    }

    // Separate global cursor: locality sampling cannot consume its progress.
    int probeCandidate(CarrierTopologyPlan plan, int home, int rank, int rotation, boolean global) {
        return global ? plan.globalVictimAt(home, rank, rotation)
                : plan.victimAt(home, rank, rotation);
    }
    private final int softSpillThreshold;
    private final AtomicLong spills = new AtomicLong();
    private final AtomicLong laneStartFailures = new AtomicLong();
    private final AtomicInteger nextLane = new AtomicInteger();
    private final AtomicInteger spillProbeSeed = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object growLock = new Object();
    /** Started lanes form the prefix [0, startedLanes) under demandGrowth. */
    private volatile int startedLanes;

    ActorAffinityDispatcher(int parallelism, int capacity, int[] cpus,
                            IntFunction<ExecutorService> factory) {
        this(parallelism, capacity, cpus, factory, false);
    }

    ActorAffinityDispatcher(int parallelism, int capacity, int[] cpus,
                            IntFunction<ExecutorService> factory, boolean demandGrowth) {
        this(parallelism, capacity, cpus, factory, demandGrowth, defaultStealGraceNanos());
    }

    /** Default 50 us; {@code ores.actor.lane.steal-grace-micros < 0} disables idle stealing. */
    static long defaultStealGraceNanos() {
        long micros = Long.getLong("ores.actor.lane.steal-grace-micros", 50L);
        if (micros > 10_000L) {
            throw new IllegalArgumentException(
                    "ores.actor.lane.steal-grace-micros must be at most 10000");
        }
        return micros < 0 ? -1L : TimeUnit.MICROSECONDS.toNanos(micros);
    }

    ActorAffinityDispatcher(int parallelism, int capacity, int[] cpus,
                            IntFunction<ExecutorService> factory, boolean demandGrowth,
                            long stealGraceNanos) {
        if (parallelism < 1 || capacity < 1) throw new IllegalArgumentException("invalid lane limits");
        // Hard CPU binding is a placement constraint that stealing must not bypass.
        this.stealGraceNanos = cpus.length == 0 ? stealGraceNanos : -1L;
        this.probesByLane = new AtomicIntegerArray(parallelism * PAD);
        this.probeWaiters = new AtomicReferenceArray<>(parallelism);
        this.cpus = cpus.clone();
        for (int cpu : cpus) NativeCarrierExecutor.requireAllowedCpu(cpu);
        // Pinned lanes are strict placement; demand growth would move actors.
        this.demandGrowth = demandGrowth && cpus.length == 0;
        this.queueSlots = new Semaphore(capacity);
        this.queuedByLane = new AtomicIntegerArray(parallelism * PAD);
        this.runningByLane = new AtomicIntegerArray(parallelism * PAD);
        this.softSpillThreshold = Math.max(1, capacity / parallelism);
        var created = new ArrayList<ExecutorService>();
        try {
            for (int i = 0; i < parallelism; i++) created.add(Objects.requireNonNull(factory.apply(i)));
        } catch (RuntimeException | Error failure) {
            created.forEach(ExecutorService::shutdownNow);
            throw failure;
        }
        lanes = List.copyOf(created);
        this.startedLanes = this.demandGrowth ? 0 : parallelism;
    }

    int reserveLane() {
        int span = demandGrowth ? Math.max(1, startedLanes) : lanes.size();
        return Math.floorMod(nextLane.getAndIncrement(), span);
    }
    int cpuForLane(int lane) { return cpus.length == 0 ? -1 : cpus[lane % cpus.length]; }
    boolean nativeCarriers() { return lanes.stream().allMatch(NativeCarrierExecutor.class::isInstance); }
    long softSpills() { return spills.get(); }
    long laneStartFailures() { return laneStartFailures.get(); }
    int parallelism() { return lanes.size(); }

    /** True when an actor should adopt the lane its turn was moved to. */
    boolean rehomesOnSpill() { return demandGrowth; }

    /** Lanes whose carrier has been started (demand growth) or all lanes otherwise. */
    int startedLanes() { return startedLanes; }

    /** OS carriers actually started across all lanes (diagnostics; O(lanes)). */
    int startedCarriers() {
        int total = 0;
        for (ExecutorService lane : lanes) {
            if (lane instanceof NativeCarrierExecutor nativeLane) {
                if (nativeLane.isStarted()) total += nativeLane.getMaximumPoolSize();
            } else if (lane instanceof ThreadPoolExecutor pool) {
                total += pool.getPoolSize();
            }
        }
        return total;
    }

    /**
     * Start the carrier for {@code lane} before an actor placed there is
     * published. Under demand growth this starts the prefix up to that lane;
     * with fixed lanes it starts just that lane. Idempotent.
     *
     * @throws IllegalStateException if a carrier could not be created
     * @throws RejectedExecutionException if the dispatcher is closed
     */
    void ensureLaneStarted(int lane) {
        if (lane < 0 || lane >= lanes.size()) {
            throw new IllegalArgumentException("invalid actor dispatch lane");
        }
        // The admission bootstrap and close share one lock. The caller must
        // not publish an actor after accepting a successful start on a lane
        // that was concurrently shut down.
        synchronized (growLock) {
            if (closed.get()) throw new RejectedExecutionException("actor lanes closed");
            if (!demandGrowth) {
                startLaneCarrier(lanes.get(lane));
                return;
            }
            while (startedLanes <= lane) {
                int next = startedLanes;
                startLaneCarrier(lanes.get(next));
                startedLanes = next + 1;
            }
        }
    }

    private static void startLaneCarrier(ExecutorService lane) {
        if (lane instanceof NativeCarrierExecutor nativeLane) {
            nativeLane.ensureStarted();
        } else if (lane instanceof ThreadPoolExecutor pool && pool.getPoolSize() == 0) {
            // prestartCoreThread() may return false after shutdown. This must
            // fail first-actor admission rather than return a dead ActorRef.
            if (!pool.prestartCoreThread() && pool.getPoolSize() == 0) {
                throw new RejectedExecutionException("actor lane worker failed to start");
            }
        }
    }

    /** Start the next lane; returns its index, or -1 when none remain or start failed. */
    private int tryGrow() {
        synchronized (growLock) {
            int next = startedLanes;
            if (next >= lanes.size() || closed.get()) return -1;
            try {
                startLaneCarrier(lanes.get(next));
            } catch (IllegalStateException | RejectedExecutionException | OutOfMemoryError startFailure) {
                // Out of OS threads: keep serving on the lanes we already have.
                laneStartFailures.incrementAndGet();
                return -1;
            }
            startedLanes = next + 1;
            return next;
        }
    }

    private boolean laneBusy(int lane) {
        int slot = lane * PAD;
        return queuedByLane.get(slot) > 0 || runningByLane.get(slot) > 0;
    }

    private int selectLane(int preferred) {
        if (preferred < 0 || preferred >= lanes.size()) {
            throw new IllegalArgumentException("invalid actor dispatch lane");
        }
        if (demandGrowth) return selectGrowingLane(preferred);
        // Explicit CPU binding is strict, not a best-effort migration hint.
        if (cpus.length != 0) return preferred;
        int queued = queuedByLane.get(preferred * PAD);
        if (queued < softSpillThreshold) return preferred;
        // Only a congested soft lane probes other queues. Bound cache-line
        // reads to 64 total; rotated sampling avoids a permanent hot prefix.
        return leastQueued(preferred, queued, lanes.size());
    }

    private int selectGrowingLane(int preferred) {
        int started = startedLanes;
        if (started == 0) {
            ensureLaneStarted(0);
            started = startedLanes;
        }
        if (preferred < started && !laneBusy(preferred)) return preferred;
        for (int i = 0; i < started; i++) {
            if (!laneBusy(i)) return i;
        }
        if (started < lanes.size()) {
            int grown = tryGrow();
            if (grown >= 0) return grown;
            started = startedLanes;
        }
        int home = preferred < started ? preferred : 0;
        int homeQueued = queuedByLane.get(home * PAD);
        if (homeQueued < softSpillThreshold) return home;
        return leastQueued(home, homeQueued, started);
    }

    /** Bounded probe of the first {@code span} lanes in the padded counter column. */
    private int leastQueued(int preferred, int preferredQueued, int span) {
        return SoftLaneSelector.select(preferred, preferredQueued, queuedByLane, PAD, span,
                spillProbeSeed.getAndIncrement());
    }

    /**
     * Dispatch a turn for an actor whose home is {@code lane}.
     *
     * @return the lane the turn was actually placed on
     */
    int executeOnLane(int lane, Runnable command) {
        Objects.requireNonNull(command);
        return executeOnLane(lane, ignored -> command.run(), command, false);
    }

    /**
     * Dispatch with an observation of the lane that actually ENTERS the turn.
     * Submission placement and physical execution may differ after an idle
     * steal; an actor may only update its soft home hint from the latter.
     * The callback is executed exactly once by the winning QueuedTurn claim,
     * not by a submitting or completion thread. This is no ownership token.
     */
    int executeOnLane(int lane, IntConsumer command) {
        return executeOnLane(lane, command, null, false);
    }

    /**
     * Dispatch the next turn of an actor whose turn is ending on {@code lane},
     * from that lane's own carrier. The lane counts as busy only because of the
     * ending turn, so with nothing queued there the carrier takes this turn
     * next. Moving it would wake another carrier for every turn of an actor
     * that has more work.
     */
    int continueOnLane(int lane, IntConsumer command) {
        return executeOnLane(lane, command, null, true);
    }

    /** Preserve the original Runnable for legacy shutdownNow() callers only. */
    private int executeOnLane(int lane, IntConsumer command, Runnable legacyCommand,
                              boolean endingTurn) {
        Objects.requireNonNull(command);
        if (closed.get() || !queueSlots.tryAcquire()) throw new RejectedExecutionException("actor lane queue unavailable");
        // This is a dispatch-placement choice, not an ownership transfer:
        // ActorCell's physical execution lease still guards serial entry.
        boolean stay = endingTurn && queuedByLane.get(lane * PAD) == 0
                && runningByLane.get(lane * PAD) == 1;
        int target;
        long failedStarts = laneStartFailures.get();
        try {
            target = stay ? lane : selectLane(lane);
        } catch (RuntimeException | Error failure) {
            queueSlots.release();
            throw failure;
        }
        QueuedTurn task = new QueuedTurn(command, target, legacyCommand);
        queuedByLane.incrementAndGet(target * PAD);
        try {
            if (closed.get()) throw new RejectedExecutionException("actor lanes closed");
            lanes.get(target).execute(task);
            if (target != lane) spills.incrementAndGet();
            // A lane's own work ends its probe's wait instead of sitting it out.
            if (probesByLane.get(target * PAD) != 0) {
                LockSupport.unpark(probeWaiters.get(target)); // null is a no-op
            }
            // Checked only after the turn is in the lane's queue: a lane that
            // goes idle first looks there (see offerWaitingTurnTo), so either
            // this thread sees that lane idle or that lane sees this turn.
            // A turn that stays is normally behind only the turn that is ending
            // here. If other work slipped in ahead of it, its submitter may find
            // that work already started and offer nothing, so offer this turn.
            if (stealGraceNanos >= 0 && (!stay || queuedByLane.get(target * PAD) > 1)
                    && hasTurnBehindOtherWork(target) && task.pending()) {
                offerToIdleLane(task, target, failedStarts);
            }
            return target;
        } catch (RuntimeException | Error failure) {
            task.rejectAdmission();
            throw failure;
        }
    }

    long steals() { return steals.get(); }

    /** Free queue slots; equals capacity when nothing is queued (tests). */
    int availableQueueSlots() { return queueSlots.availablePermits(); }

    /** Queued plus running turns across all lanes (tests). */
    int outstandingTurns() {
        int total = 0;
        for (int i = 0; i < lanes.size(); i++) {
            total += queuedByLane.get(i * PAD) + runningByLane.get(i * PAD);
        }
        return total;
    }

    /**
     * A turn queued behind other work may be taken by an idle soft lane once
     * it has waited the grace. The probe and the original queue entry race on
     * the turn's claim, so it runs exactly once; the ActorCell lease still
     * serializes the actor itself. At most one probe waits on any lane.
     *
     * <p>When every lane is busy the turn is not forgotten: each lane
     * looks for such turns as it goes idle, in {@link #offerWaitingTurnTo}.</p>
     */
    private void offerToIdleLane(QueuedTurn task, int home, long failedStarts) {
        while (task.pending()) {
            int span = demandGrowth ? startedLanes : lanes.size();
            if (offerToStartedLane(task, home, span) || span == lanes.size()) return;
            // Two submitters can pick the same idle lane, leaving one turn
            // behind the other while a further lane has never been started. If
            // starting one failed during this dispatch, do not ask again at once.
            if (laneStartFailures.get() != failedStarts) return;
            // The new lane is offered the turn on the next pass. Another
            // submitter may take that lane first, so keep going until a lane
            // accepts or none is left to start.
            if (tryGrow() < 0 && startedLanes == span) return;
        }
    }

    private boolean offerToStartedLane(QueuedTurn task, int home, int span) {
        if (span < 2) return false;
        // Every other lane, not a sample: an idle lane that is skipped here has
        // already looked for waiting turns and will not look again by itself.
        int limit = span - 1;
        CarrierTopologyPlan plan = localityPlan;
        if (plan != null && plan.workerCount() == span) {
            boolean global = (stealProbeSeed.getAndIncrement() & 3) == 3;
            int rotation = global ? globalProbeSeed.getAndIncrement()
                    : localityProbeSeed.getAndIncrement();
            for (int rank = 0; rank < limit; rank++) {
                if (offerProbe(task, probeCandidate(plan, home, rank, rotation, global))) return true;
            }
            return false;
        }
        int cursor = Math.floorMod(stealProbeSeed.getAndIncrement(), span);
        for (int checked = 0; checked < limit;) {
            if (cursor != home) {
                if (offerProbe(task, cursor)) return true;
                checked++;
            }
            if (++cursor == span) cursor = 0;
        }
        return false;
    }

    /**
     * True when a turn queued on {@code lane} has other work ahead of it. A
     * single queued turn on a lane that runs nothing is next on its own
     * carrier. Queued is read first: a turn is counted as running before it
     * leaves the queued count, so it is never missed in between.
     */
    private boolean hasTurnBehindOtherWork(int lane) {
        int queued = queuedByLane.get(lane * PAD);
        return queued > 1 || queued == 1 && runningByLane.get(lane * PAD) > 0;
    }

    /**
     * Called on {@code idle}'s own carrier after each entry it finishes, and by
     * a thief that removed an entry the lane would otherwise have finished. A
     * turn is offered to an idle lane when it is submitted; if there was none,
     * or the chosen lane then got work of its own, this is what keeps the turn
     * from waiting for as long as the turn ahead of it runs.
     */
    private void offerWaitingTurnTo(int idle) {
        if (stealGraceNanos < 0 || closed.get() || laneBusy(idle)
                || probesByLane.get(idle * PAD) != 0) return;
        int span = demandGrowth ? startedLanes : lanes.size();
        for (int step = 1; step < span; step++) {
            int home = (idle + step) % span;
            if (!hasTurnBehindOtherWork(home)) continue;
            QueuedTurn waiting = firstPendingTurn(lanes.get(home));
            if (waiting != null) {
                offerProbe(waiting, idle);
                return;
            }
        }
    }

    /** Oldest turn in the lane's queue that no carrier has entered, or null. */
    private static QueuedTurn firstPendingTurn(ExecutorService lane) {
        Iterable<Runnable> queue;
        if (lane instanceof NativeCarrierExecutor nativeLane) queue = nativeLane.queuedTasks();
        else if (lane instanceof ThreadPoolExecutor pool) queue = pool.getQueue();
        else return null;
        for (Runnable entry : queue) {
            if (entry instanceof QueuedTurn turn && turn.pending()) return turn;
        }
        return null;
    }

    private static boolean removeQueued(ExecutorService lane, QueuedTurn turn) {
        if (lane instanceof NativeCarrierExecutor nativeLane) return nativeLane.remove(turn);
        if (lane instanceof ActorRuntime.ReceiptActorExecutor counted) return counted.withdrawQueued(turn);
        return lane instanceof ThreadPoolExecutor pool && pool.remove(turn);
    }

    private boolean offerProbe(QueuedTurn task, int lane) {
        int slot = lane * PAD;
        if (closed.get() || queuedByLane.get(slot) != 0 || runningByLane.get(slot) != 0
                || !probesByLane.compareAndSet(slot, 0, 1)) return false;
        try {
            lanes.get(lane).execute(new StealProbe(task, lane));
        } catch (RejectedExecutionException closedLane) {
            probesByLane.set(slot, 0);
            return true;
        }
        // Work that reached the lane after the checks above may be ahead of the
        // probe and block it, so offer the turn to another lane as well. Work
        // that arrives after the probe finds its turn behind it instead. If the
        // turn has started, the lane may be busy only because it took it.
        return !task.pending()
                || queuedByLane.get(slot) == 0 && runningByLane.get(slot) == 0;
    }

    /** Waits out the grace on an idle lane, then runs the turn if it is still pending. */
    private final class StealProbe implements Runnable {
        private final QueuedTurn task;
        private final int thief;

        private StealProbe(QueuedTurn task, int thief) {
            this.task = task;
            this.thief = thief;
        }

        void withdrawAfterSeal() {
            // This physical probe has been removed, so it cannot claim the
            // logical turn. Its home wrapper and claim remain authoritative.
            probesByLane.set(thief * PAD, 0);
        }

        @Override public void run() {
            try {
                probeWaiters.set(thief, Thread.currentThread());
                try {
                    long remaining = stealGraceNanos - (System.nanoTime() - task.queuedAtNanos);
                    while (remaining > 0 && task.pending() && queuedByLane.get(thief * PAD) == 0
                            && !closed.get()) {
                        LockSupport.parkNanos(this, remaining);
                        remaining = stealGraceNanos - (System.nanoTime() - task.queuedAtNanos);
                    }
                } finally {
                    probeWaiters.set(thief, null);
                    // Busy before the slot is free: the next probe offered here
                    // would wait behind the turn this one is about to run.
                    runningByLane.incrementAndGet(thief * PAD);
                    probesByLane.set(thief * PAD, 0);
                }
                if (task.runOn(thief, true)) steals.incrementAndGet();
            } finally {
                // This lane left the turn for work of its own. Another lane may
                // be idle, and would not look again by itself.
                if (task.pending() && !closed.get() && hasTurnBehindOtherWork(task.assignedLane)) {
                    offerToIdleLane(task, task.assignedLane, laneStartFailures.get());
                }
                offerWaitingTurnTo(thief);
            }
        }
    }

    private final class QueuedTurn implements Runnable {
        private final IntConsumer command;
        private final Runnable legacyCommand;
        private final int assignedLane;
        private final long queuedAtNanos = System.nanoTime();
        // 0=pending, 1=entered, 2=rejected. The task itself is the lock:
        // no additional per-dispatch claim allocation in the actor hot path.
        private int claim;
        private QueuedTurn(IntConsumer command, int assignedLane, Runnable legacyCommand) {
            this.command = command;
            this.legacyCommand = legacyCommand;
            this.assignedLane = assignedLane;
        }
        private synchronized boolean pending() {
            return claim == 0;
        }
        /** Only for whoever settled the claim, so exactly once per turn. */
        private void releaseSlot() {
            queuedByLane.decrementAndGet(assignedLane * PAD);
            queueSlots.release();
        }
        private boolean rejectAdmission() {
            synchronized (this) {
                if (claim != 0) return false;
                claim = 2;
                releaseSlot();
            }
            return true;
        }
        /** The physical original is already removed. Only a winning entry on
         * another lane proves that this wrapper represents redundant work. A
         * previously rejected claim is still a never-entered logical turn. */
        private boolean settleRemovedAsWithdrawal() {
            synchronized (this) {
                if (claim == 1) return true;
                if (claim == 2) return false;
                claim = 2;
            }
            releaseSlot();
            return false;
        }

        @Override public void run() {
            try {
                runOn(assignedLane, false);
            } finally {
                offerWaitingTurnTo(assignedLane);
            }
        }

        /**
         * A stolen turn must not keep a place in its home lane's bounded queue:
         * a long-blocked lane would fill with finished entries and reject valid
         * turns. The permit is returned only once that place is free.
         */
        private void leaveHomeQueue(int lane) {
            boolean removed;
            try {
                removed = lane != assignedLane && removeQueued(lanes.get(assignedLane), this);
            } finally {
                queueSlots.release();
            }
            // The home lane would have looked for waiting turns after this
            // entry, so do it on its behalf.
            if (removed) offerWaitingTurnTo(assignedLane);
        }

        /**
         * Runs the turn on {@code lane} if nobody claimed it first. With
         * {@code fromProbe}, a lane that has been given work of its own
         * leaves the turn queued and runs its own work first. The probe has
         * already marked its lane as running; the mark is cleared here.
         */
        private boolean runOn(int lane, boolean fromProbe) {
            // Mark running before reading or leaving the queued count. The lane
            // never looks idle while this turn is on its carrier, and a turn
            // submitted here meanwhile either stops the steal or sees it.
            int slot = lane * PAD;
            if (!fromProbe) runningByLane.incrementAndGet(slot);
            try {
                if (fromProbe && (queuedByLane.get(slot) != 0 || closed.get())) return false;
                synchronized (this) {
                    if (claim != 0) return false;
                    claim = 1;
                    // Uncounted with the claim: a carrier that finds the turn
                    // claimed must not still see it counted on its own lane.
                    queuedByLane.decrementAndGet(assignedLane * PAD);
                }
                try {
                    leaveHomeQueue(lane);
                } finally {
                    // Already claimed, so no other carrier would run it.
                    command.accept(lane);
                }
                return true;
            } finally {
                runningByLane.decrementAndGet(slot);
            }
        }
    }

    @Override public void execute(Runnable command) { executeOnLane(reserveLane(), command); }
    @Override public void shutdown() { shutdownNow(); }
    @Override public List<Runnable> shutdownNow() {
        synchronized (growLock) {
            closed.set(true);
            var abandoned = new ArrayList<Runnable>();
            boolean unexpected = false;
            for (var lane : lanes) {
                // The owner of a physical queue removes entries under its own
                // shutdown fence. Classify each removed wrapper once, at the
                // affinity claim that determines whether any logical command
                // was actually lost.
                List<Runnable> pendingTurns;
                if (lane instanceof NativeCarrierExecutor nativeLane) {
                    pendingTurns = nativeLane.shutdownAffinityLane(this::withdrawObsolete);
                } else if (lane instanceof ActorRuntime.ReceiptActorExecutor jvmLane) {
                    pendingTurns = jvmLane.shutdownAffinityLane(this::withdrawObsolete);
                } else {
                    pendingTurns = JavaPoolReceipt.settleDiscarded(lane.shutdownNow(), null, this::withdrawObsolete);
                }
                for (var pending : pendingTurns) {
                    if (!(pending instanceof QueuedTurn task)) {
                        unexpected = true;
                        continue;
                    }
                    // Lane-aware callbacks must never escape for execution on a
                    // foreign shutdown caller. The already rejected QueuedTurn
                    // is inert on replay; legacy Runnable return remains intact.
                    abandoned.add(task.legacyCommand != null ? task.legacyCommand : task);
                }
            }
            if (unexpected) throw new IllegalStateException("unclassified actor lane command removed during shutdown");
            return List.copyOf(abandoned);
        }
    }
    private boolean withdrawObsolete(Runnable removed) {
        if (removed instanceof StealProbe probe) {
            probe.withdrawAfterSeal();
            return true;
        }
        return removed instanceof QueuedTurn task && task.settleRemovedAsWithdrawal();
    }
    @Override public boolean isShutdown() { return closed.get(); }
    @Override public boolean isTerminated() { return lanes.stream().allMatch(ExecutorService::isTerminated); }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        long budget = unit.toNanos(timeout);
        long start = System.nanoTime();
        for (var lane : lanes) {
            if (!lane.awaitTermination(Math.max(0, budget - (System.nanoTime() - start)), TimeUnit.NANOSECONDS)) return false;
        }
        return true;
    }
}
