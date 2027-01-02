package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Objects;
import java.util.HashSet;
import java.util.concurrent.Semaphore;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runtime-only monotonic timer source for compiler-lowered sleep/after/interval.
 *
 * <p>Expiration settles an OresFuture; it NEVER executes guest code. An
 * OresScheduler await resumes on the original scheduler's next dispatch.
 * A guest context owns this helper and closes it before retiring the VM.
 * Standalone host users close it explicitly. Close revokes registrations;
 * already-running callbacks and guest frames require physical settlement. Actor heap reclamation requires a
 * separate scheduler/continuation retirement acknowledgement.</p>
 */
public final class OresTimers implements AutoCloseable {
    private static final int MAX_ACTIVE_PER_OWNER = 4096;
    private static final int MAX_INTERVALS_PER_OWNER = 4096;
    // Per-context limits alone are insufficient when an untrusted application
    // creates thousands of timer owners against the shared host clock.
    static final int MAX_GLOBAL_ACTIVE_TIMERS = 16384;
    static final int MAX_GLOBAL_LIVE_INTERVALS = 16384;
    // Callback timers are queued as scheduler tasks only; actor mailbox
    // admission remains a separate, unimplemented source-level integration.
    private static final ThreadLocal<Boolean> IN_CLOCK_THREAD =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final Semaphore GLOBAL_SLOTS =
            new Semaphore(MAX_GLOBAL_ACTIVE_TIMERS);
    private static final Semaphore GLOBAL_CALLBACK_SLOTS =
            new Semaphore(MAX_GLOBAL_ACTIVE_TIMERS);
    // An idle interval owns no scheduled tick, but still retains context
    // capability/state. Many timer owners must not bypass that memory budget.
    private static final Semaphore GLOBAL_INTERVAL_SLOTS =
            new Semaphore(MAX_GLOBAL_LIVE_INTERVALS);

    static int availableGlobalCallbackSlots() {
        return GLOBAL_CALLBACK_SLOTS.availablePermits();
    }

    static int availableGlobalTimerSlots() {
        return GLOBAL_SLOTS.availablePermits();
    }

    static int availableGlobalIntervalSlots() {
        return GLOBAL_INTERVAL_SLOTS.availablePermits();
    }
    // Standalone host timers use the shared monotonic clock.
    // Do not resolve that driver from a class initializer: a native-image
    // build must not start a process timer thread or capture its nanoTime origin.
    private static MonotonicTimerDriver clock() {
        return MonotonicTimerDriver.shared();
    }

    private final NioReadinessGroup vmReadiness;

    public OresTimers() {
        this.vmReadiness = null;
    }

    OresTimers(NioReadinessGroup vmReadiness) {
        this.vmReadiness = Objects.requireNonNull(vmReadiness);
    }

    private final Object admission = new Object();
    private final Set<OresFuture<Void>> active = new HashSet<>();
    private final Set<Interval> intervals = new HashSet<>();
    private final Set<TimerHandle> callbackTimers = new HashSet<>();
    private volatile boolean closed;

    /**
     * Complete after the duration measured on a monotonic clock.
     * Cancellation removes the scheduled host callback, not an actor turn.
     */
    public OresFuture<Void> afterNanos(long delayNanos) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        // Measure from before registration. Never add delayNanos to an
        // arbitrary System.nanoTime() origin: signed overflow is legal there.
        final long startedNs = System.nanoTime();
        AtomicLong scheduled = new AtomicLong();
        AtomicReference<OresFuture<Void>> vmAlarm = new AtomicReference<>();
        OresFuture<Void> future = new OresFuture<>(() -> {
            OresFuture<Void> alarm = vmAlarm.getAndSet(null);
            if (alarm != null) alarm.cancelFromRuntime();
            long event = scheduled.getAndSet(0);
            if (event != 0) clock().cancel(event);
        });
        synchronized (admission) {
            if (closed) throw new RejectedExecutionException("timer owner closed");
            if (active.size() >= MAX_ACTIVE_PER_OWNER) {
                throw new RejectedExecutionException("timer owner admission is full");
            }
            if (!GLOBAL_SLOTS.tryAcquire()) {
                throw new RejectedExecutionException("global timer admission is full");
            }
            // Register cleanup BEFORE arming the timer. A zero-delay
            // expiration is allowed to run before armAfter() returns.
            boolean registeredCleanup = false;
            try {
                future.whenCompleteRuntime((ignored, failure) -> {
                    // Never retain completed/cancelled timers or their slots.
                    synchronized (admission) {
                        active.remove(future);
                    }
                    GLOBAL_SLOTS.release();
                });
                registeredCleanup = true;
                active.add(future);
                if (vmReadiness != null) {
                    // Retain the same owner and global admission credits. The
                    // VM wheel owns the deadline and the existing poll lease
                    // publishes its result on a CONTROL carrier.
                    OresFuture<Void> alarm = vmReadiness.afterNanos(delayNanos);
                    vmAlarm.set(alarm);
                    alarm.whenCompleteRuntime((ignored, failure) -> {
                        vmAlarm.compareAndSet(alarm, null);
                        boolean wasClock = Boolean.TRUE.equals(IN_CLOCK_THREAD.get());
                        IN_CLOCK_THREAD.set(Boolean.TRUE);
                        try {
                            if (alarm.isCancelled()) future.cancel(false);
                            else if (failure != null) future.failFromRuntime(OresFuture.unwrap(failure));
                            else future.completeFromRuntime(null);
                        } finally {
                            if (!wasClock) IN_CLOCK_THREAD.remove();
                        }
                    });
                    return future;
                }
                // A scheduler or platform timer may fire before its nominal
                // deadline. Recheck the same monotonic origin before settling.
                // Rescheduling is only an implementation detail of the host
                // timer; it never executes a guest continuation on the clock driver.
                Runnable expire = new Runnable() {
                    @Override public void run() {
                        IN_CLOCK_THREAD.set(Boolean.TRUE);
                        try {
                            if (future.isDone()) return;
                            long elapsedNs = System.nanoTime() - startedNs;
                            if (elapsedNs < 0 || elapsedNs < delayNanos) {
                                long remainingNs = elapsedNs < 0
                                        ? delayNanos : delayNanos - elapsedNs;
                                // Serialize initial arm and rearm publication.
                                // A dequeued callback can run before armAfter()
                                // returns, so it must not overwrite a newer handle.
                                synchronized (admission) {
                                    if (future.isDone()) return;
                                    try {
                                        long retry = clock().armAfter(remainingNs, this);
                                        scheduled.set(retry);
                                        if (future.isDone()) clock().cancel(retry);
                                    } catch (RejectedExecutionException unavailable) {
                                        future.failFromRuntime(unavailable);
                                    }
                                }
                                return;
                            }
                            future.completeFromRuntime(null);
                        } finally {
                            IN_CLOCK_THREAD.remove();
                        }
                    }
                };
                long first = clock().armAfter(delayNanos, expire);
                scheduled.set(first);
                if (future.isDone()) clock().cancel(first);
            } catch (RuntimeException | Error failure) {
                // No Future escapes before this block exits. Settle it to
                // run the same exact-once cleanup on failed admission.
                if (registeredCleanup) {
                    future.failFromRuntime(failure);
                } else {
                    GLOBAL_SLOTS.release();
                }
                throw failure;
            }
        }
        return future;
    }

    public OresFuture<Void> sleepNanos(long delayNanos) {
        return afterNanos(delayNanos);
    }

    /**
     * Observe a Future with a monotonic deadline, WITHOUT taking ownership of
     * its producer. No new source Task or carrier is required: the clock only
     * settles a separate observer Future, and await re-enters its own scheduler.
     *
     * <p>Canceling this observer or reaching its deadline detaches the observer
     * and revokes its timer, but never cancels the input Future. An owned Task
     * requires separate cancellation authority and physical retirement fencing.
     * This host primitive is not yet a guest time.timeout builtin.</p>
     */
    public <T> OresFuture<T> timeoutNanos(long delayNanos, OresFuture<T> source) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        Objects.requireNonNull(source, "source");

        final AtomicReference<OresFuture<Void>> clock = new AtomicReference<>();
        final AtomicReference<OresFuture.RuntimeWaiterRegistration<T>> observation =
                new AtomicReference<>();
        final OresFuture<T> bounded = new OresFuture<>(() -> {
            OresFuture<Void> timer = clock.getAndSet(null);
            if (timer != null) timer.cancel(false);
        });

        // Both success and terminal failure must release the timer and detach
        // the observer; cancellation additionally runs the same revoker.
        bounded.whenCompleteRuntime((value, failure) -> {
            OresFuture.RuntimeWaiterRegistration<T> subscription =
                    observation.getAndSet(null);
            if (subscription != null) subscription.detach();
            OresFuture<Void> timer = clock.getAndSet(null);
            if (timer != null) timer.cancel(false);
        });

        // Subscribe first: an already-settled producer wins even for delay=0.
        OresFuture.RuntimeWaiterRegistration<T> subscription =
                source.whenCompleteRuntimeCancellable((value, failure) -> {
                    if (source.isCancelled()) bounded.cancel(false);
                    else if (failure != null) bounded.failFromRuntime(
                            OresFuture.unwrap(failure));
                    else bounded.completeFromRuntime(value);
                });
        observation.set(subscription);
        if (bounded.isDone()) {
            subscription.detach();
            observation.compareAndSet(subscription, null);
            return bounded;
        }

        final OresFuture<Void> timer;
        try {
            timer = afterNanos(delayNanos);
        } catch (RuntimeException | Error rejected) {
            subscription.detach();
            observation.compareAndSet(subscription, null);
            if (bounded.isDone()) return bounded;
            throw rejected;
        }
        clock.set(timer);
        if (bounded.isDone()) timer.cancel(false);

        // A timer can publish its terminal state before releasing its owner
        // slot. Wait for that cleanup before propagating the timer's outcome.
        // This only settles the observer; the shared producer is untouched.
        timer.whenNotificationsDrainedRuntime(() -> timer.whenCompleteRuntime((ignored, failure) -> {
            if (failure == null) bounded.failFromRuntime(
                    new TimeoutException("timer deadline exceeded"));
            else if (timer.isCancelled()) bounded.cancel(false);
            else bounded.failFromRuntime(OresFuture.unwrap(failure));
        }));
        return bounded;
    }

    /**
     * Host-runtime one-shot callback substrate. This is NOT a guest-language
     * time.set_timer builtin and cannot bypass an actor's mailbox/CONTROL lane.
     * The passed scheduler must be the actual owner of the callback's lifetime.
     * In particular, actor callers may not use a generic scheduler here until
     * actor-local source callback admission and lexical capture checks exist.
     */
    public TimerHandle setTimerNanos(long delayNanos, OresScheduler scheduler,
                                    Runnable callback) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(callback, "callback");
        // Until actor-local CONTROL admission exists, do not turn a generic
        // scheduler callback into a back door around actor single-writer turns.
        if (ActorRuntime.inActorExecution() || ActorRuntime.inActorGroupMailmanExecution()) {
            throw new IllegalStateException(
                    "actor timer callbacks require actor-owned CONTROL admission");
        }
        final TimerHandle handle = new TimerHandle(scheduler, callback);
        final OresFuture<Void> deadline;
        synchronized (admission) {
            if (closed) throw new RejectedExecutionException("timer owner closed");
            if (callbackTimers.size() >= MAX_ACTIVE_PER_OWNER) {
                throw new RejectedExecutionException("timer callback owner admission is full");
            }
            if (!GLOBAL_CALLBACK_SLOTS.tryAcquire()) {
                throw new RejectedExecutionException("global callback admission is full");
            }
            try {
                callbackTimers.add(handle);
                // Reentrant owner admission lock: afterNanos acquires the same
                // monitor and registers the monotonic deadline atomically
                // against concurrent owner close.
                deadline = afterNanos(delayNanos);
                handle.deadline = deadline;
            } catch (RuntimeException | Error failure) {
                callbackTimers.remove(handle);
                GLOBAL_CALLBACK_SLOTS.release();
                throw failure;
            }
        }
        deadline.whenCompleteRuntime((value, failure) -> handle.onDeadline(failure));
        return handle;
    }

    public final class TimerHandle {
        private static final int ARMED = 0;
        private static final int READY = 1;
        private static final int RUNNING = 2;
        private static final int DONE = 3;
        private static final int CANCELLED = 4;

        private final OresScheduler scheduler;
        private final Runnable callback;
        private final AtomicInteger state = new AtomicInteger(ARMED);
        private final AtomicReference<OresFuture<Void>> queued = new AtomicReference<>();
        private final OresFuture<Void> completion;
        private volatile OresFuture<Void> deadline;

        private TimerHandle(OresScheduler scheduler, Runnable callback) {
            this.scheduler = scheduler;
            this.callback = callback;
            // Admit cancellation by atomically revoking callback execution
            // authority, BEFORE publishing cancelled Future state.
            this.completion = new OresFuture<>(() -> {
                for (;;) {
                    final int observed = state.get();
                    if (observed != ARMED && observed != READY) return false;
                    if (state.compareAndSet(observed, CANCELLED)) return true;
                }
            }, () -> {
                OresFuture<Void> timer = deadline;
                if (timer != null) timer.cancel(false);
                OresFuture<Void> job = queued.get();
                if (job != null) job.cancel(false);
            });
            completion.whenCompleteRuntime((value, failure) -> {
                synchronized (admission) {
                    callbackTimers.remove(this);
                }
                GLOBAL_CALLBACK_SLOTS.release();
            });
        }

        /** True only if cancellation won before callback invocation began. */
        public boolean cancel() {
            return completion.cancel(false);
        }

        /** Settles on callback success/failure, or a pre-start cancellation. */
        public OresFuture<Void> getDone() {
            return completion;
        }

        /** Read-only state observation; does not authorize callback execution. */
        public boolean isDone() {
            return completion.isDone();
        }

        private void onDeadline(Throwable failure) {
            if (failure != null) {
                if (state.compareAndSet(ARMED, DONE)) {
                    completion.failFromRuntime(OresFuture.unwrap(failure));
                }
                return;
            }
            if (!state.compareAndSet(ARMED, READY)) return;

            final OresFuture<Void> job;
            try {
                job = scheduler.startSync(() -> {
                    // This check happens on the owning scheduler's dispatch,
                    // after any competing cancellation or owner teardown.
                    if (!state.compareAndSet(READY, RUNNING)) return null;
                    try {
                        // An inline executor must NEVER turn the monotonic
                        // clock thread into a guest execution thread.
                        if (Boolean.TRUE.equals(IN_CLOCK_THREAD.get())) {
                            throw new IllegalStateException(
                                "clock thread cannot execute a timer callback");
                        }
                        callback.run();
                        state.set(DONE);
                        completion.completeFromRuntime(null);
                    } catch (RuntimeException | Error callbackFailure) {
                        state.set(DONE);
                        completion.failFromRuntime(callbackFailure);
                        throw callbackFailure;
                    }
                    return null;
                });
            } catch (RuntimeException | Error submitFailure) {
                if (state.compareAndSet(READY, DONE)) {
                    completion.failFromRuntime(submitFailure);
                }
                return;
            }
            queued.set(job);
            if (state.get() == CANCELLED) job.cancel(false);
            // The scheduler may close before the queued callback starts.
            // Never claim a RUNNING callback has physically quiesced just
            // because the scheduler's outward Future was cancelled.
            job.whenCompleteRuntime((ignored, jobFailure) -> {
                if (state.compareAndSet(READY, DONE)) {
                    if (jobFailure != null) {
                        completion.failFromRuntime(OresFuture.unwrap(jobFailure));
                    } else {
                        completion.failFromRuntime(new IllegalStateException(
                            "timer callback scheduler settled without executing callback"));
                    }
                }
            });
        }
    }

    /** Demand-driven fixed-delay interval: only next() arms a timer. */
    public Interval intervalNanos(long periodNanos) {
        return openInterval(periodNanos, false);
    }

    /**
     * Host-only fixed-phase monotonic interval. The epoch is captured at
     * admission; next() selects the latest due release or the next future
     * release; a successful wake recomputes the latest due index. Returned indices may skip.
     * This does not implement guest periodic actors or deadline guarantees.
     */
    public Interval phaseLockedIntervalNanos(long periodNanos) {
        return openInterval(periodNanos, true);
    }

    private Interval openInterval(long periodNanos, boolean phaseLocked) {
        if (periodNanos <= 0) {
            throw new IllegalArgumentException("interval period must be positive");
        }
        synchronized (admission) {
            if (closed) throw new RejectedExecutionException("timer owner closed");
            if (intervals.size() >= MAX_INTERVALS_PER_OWNER) {
                throw new RejectedExecutionException("interval owner admission is full");
            }
            if (!GLOBAL_INTERVAL_SLOTS.tryAcquire()) {
                throw new RejectedExecutionException("global interval admission is full");
            }
            try {
                Interval interval = new Interval(periodNanos, phaseLocked);
                intervals.add(interval);
                return interval;
            } catch (RuntimeException | Error failure) {
                GLOBAL_INTERVAL_SLOTS.release();
                throw failure;
            }
        }
    }

    public final class Interval implements AutoCloseable {
        private final long periodNanos;
        private final boolean phaseLocked;
        private final long epochNanos;
        private long delivered;
        private boolean cancelled;
        private OresFuture<Long> pending;

        private Interval(long periodNanos, boolean phaseLocked) {
            this.periodNanos = periodNanos;
            this.phaseLocked = phaseLocked;
            this.epochNanos = phaseLocked ? System.nanoTime() : 0;
        }

        /**
         * Wait for the next tick. Exactly one outstanding next() is permitted;
         * intervals neither pile up missed ticks nor execute guest callbacks.
         */
        public synchronized OresFuture<Long> next() {
            if (cancelled || closed) return cancelledNext();
            if (pending != null) {
                throw new IllegalStateException("interval already has an awaiting consumer");
            }
            // A signed nanoTime subtraction is valid for spans < 2^63 ns.
            // Fail closed on an unrepresentable span or release, before arming.
            final long previousIndex = delivered;
            final long nextIndex;
            final long delay;
            if (phaseLocked) {
                PhaseLockedIntervalSchedule.Release release = PhaseLockedIntervalSchedule.next(
                        periodNanos, previousIndex, System.nanoTime() - epochNanos);
                nextIndex = release.index();
                delay = release.delayNanos();
            } else {
                nextIndex = previousIndex + 1; // preserve legacy asynchronous overflow outcome
                delay = periodNanos;
            }
            final OresFuture<Void> wake;
            try {
                wake = afterNanos(delay);
            } catch (RejectedExecutionException rejected) {
                // Owner close racing with next() is a cancellation, not a
                // surprise synchronous exception from the interval API.
                if (closed) {
                    cancel();
                    return cancelledNext();
                }
                throw rejected;
            }
            OresFuture<Long> result = new OresFuture<>(() -> wake.cancel(false));
            pending = result;
            result.whenCompleteRuntime((value, error) -> {
                synchronized (Interval.this) {
                    if (pending == result) pending = null;
                }
            });
            wake.whenCompleteRuntime((ignored, failure) -> {
                synchronized (Interval.this) {
                    if (cancelled || result.isDone()) {
                        result.cancel(false);
                    } else if (failure instanceof CancellationException) {
                        result.cancel(false);
                    } else if (failure != null) {
                        result.failFromRuntime(OresFuture.unwrap(failure));
                    } else if (nextIndex <= 0) {
                        result.failFromRuntime(new ArithmeticException(
                                "interval tick counter overflow"));
                    } else {
                        // A Future may invoke runtime observers inline during
                        // settlement. Publish the monotonic sequence before
                        // those observers can re-enter next()/delivered().
                        // An external cancellation can beat the terminal CAS,
                        // in which case roll back before releasing this lock.
                        final long publication;
                        try {
                            publication = phaseLocked
                                    ? PhaseLockedIntervalSchedule.receipt(periodNanos, previousIndex,
                                            nextIndex, System.nanoTime() - epochNanos).index()
                                    : nextIndex;
                        } catch (ArithmeticException | IllegalArgumentException | IllegalStateException invalid) {
                            result.failFromRuntime(invalid);
                            return;
                        }
                        delivered = publication;
                        if (!result.completeFromRuntime(publication)) {
                            delivered = previousIndex;
                        }
                    }
                }
            });
            return result;
        }

        private OresFuture<Long> cancelledNext() {
            OresFuture<Long> result = new OresFuture<>();
            result.cancel(false);
            return result;
        }

        /** Return true only for the first successful interval cancellation. */
        public synchronized boolean cancel() {
            if (cancelled) return false;
            cancelled = true;
            if (pending != null) pending.cancel(false);
            synchronized (admission) {
                intervals.remove(this);
            }
            // The interval capability, not only its current tick, is charged.
            // The synchronized cancellation winner returns the slot once.
            GLOBAL_INTERVAL_SLOTS.release();
            return true;
        }

        @Override
        public void close() {
            cancel();
        }

        /** Last published release index (not a count in phase-locked mode). */
        public synchronized long delivered() {
            return delivered;
        }
    }

    @Override
    public void close() {
        final ArrayList<OresFuture<Void>> toCancel;
        final ArrayList<Interval> intervalsToClose;
        final ArrayList<TimerHandle> callbacksToClose;
        synchronized (admission) {
            if (closed) return;
            closed = true;
            toCancel = new ArrayList<>(active);
            intervalsToClose = new ArrayList<>(intervals);
            callbacksToClose = new ArrayList<>(callbackTimers);
        }
        // No admission lock may be held while cancellation notifies waiters.
        for (TimerHandle callback : callbacksToClose) callback.cancel();
        for (Interval interval : intervalsToClose) interval.cancel();
        for (OresFuture<Void> timer : toCancel) timer.cancel(false);
    }

    int activeCallbackCount() {
        synchronized (admission) {
            return callbackTimers.size();
        }
    }

    int activeIntervalCount() {
        synchronized (admission) {
            return intervals.size();
        }
    }

    int activeTimerCount() {
        synchronized (admission) {
            return active.size();
        }
    }
}
