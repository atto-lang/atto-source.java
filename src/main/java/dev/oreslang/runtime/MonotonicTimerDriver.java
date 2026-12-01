package dev.oreslang.runtime;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Monotonic wheel and bounded expiry batch. The VM polls the wheel through
 * its carrier's I/O lease. Standalone timer owners use a shared host thread.
 * Expiry actions settle runtime state outside the wheel lock.
 */
final class MonotonicTimerDriver {
    static final int BATCH = 256;
    static final long TICK_NANOS = 1_000_000L; // 1 ms wheel resolution; deadlines stay exact
    private static final int INITIAL_CAPACITY = 1024;
    private static final int MAX_CAPACITY = 1 << 22; // 4M logical timers per driver
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final ThreadLocal<Boolean> FIRING = new ThreadLocal<>();

    static boolean settlingTimer() {
        return Boolean.TRUE.equals(FIRING.get());
    }

    private static final class Holder {
        static final MonotonicTimerDriver SHARED = new MonotonicTimerDriver();
    }

    /** Process-wide driver used by {@link OresTimers}. */
    static MonotonicTimerDriver shared() {
        return Holder.SHARED;
    }

    private final long origin = System.nanoTime();
    private final Object lock = new Object();
    private final OresTimerWheel<Runnable> wheel;
    private final long[] firedHandles = new long[BATCH];
    private final Object[] firedActions = new Object[BATCH];
    private final Thread thread;
    private final Runnable wakeCarrier;
    // Published under lock. A cancelled minimum may leave an early wake until
    // the next poll, but cannot delay another timer or keep an empty wheel live.
    private volatile long nextAlarm = OresTimerWheel.NO_DEADLINE;
    // Deadline the standalone driver will next wake for.
    private volatile long parkedUntil = Long.MIN_VALUE;

    MonotonicTimerDriver() {
        this(null);
    }

    MonotonicTimerDriver(Runnable wakeCarrier) {
        this.wakeCarrier = wakeCarrier;
        wheel = new OresTimerWheel<>(wakeCarrier == null ? INITIAL_CAPACITY : 64,
                MAX_CAPACITY, TICK_NANOS, 0L);
        thread = wakeCarrier == null ? Thread.ofPlatform().daemon(true)
                .name("ores-monotonic-timer-" + IDS.incrementAndGet())
                .unstarted(this::run) : null;
        if (thread != null) thread.start();
    }

    /** Monotonic nanoseconds since this driver started; never negative. */
    long now() {
        return Math.max(0L, System.nanoTime() - origin);
    }

    /**
     * Arm {@code action} to run once {@code delayNanos} have elapsed.
     * Returns a handle for {@link #cancel}. The action may run before this
     * method returns when the delay is zero.
     */
    long armAfter(long delayNanos, Runnable action) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        long now = now();
        long deadline = delayNanos >= Long.MAX_VALUE - now ? Long.MAX_VALUE - 1 : now + delayNanos;
        long handle;
        boolean earlier;
        synchronized (lock) {
            handle = wheel.arm(deadline, action);
            if (handle == 0) throw new RejectedExecutionException("monotonic timer wheel is full");
            earlier = deadline < nextAlarm;
            nextAlarm = Math.min(nextAlarm, deadline);
        }
        if (wakeCarrier != null) {
            if (earlier) wakeCarrier.run();
        } else if (deadline < parkedUntil) {
            LockSupport.unpark(thread);
        }
        return handle;
    }

    /** True only if the timer was cancelled before its action was dequeued. */
    boolean cancel(long handle) {
        boolean cancelled;
        boolean emptied;
        synchronized (lock) {
            cancelled = wheel.cancel(handle);
            emptied = cancelled && wheel.size() == 0;
            if (emptied) nextAlarm = OresTimerWheel.NO_DEADLINE;
        }
        if (emptied && wakeCarrier != null) wakeCarrier.run();
        return cancelled;
    }

    boolean hasPending() {
        return nextAlarm != OresTimerWheel.NO_DEADLINE;
    }

    /** Relative wait in nanoseconds, or -1 for an empty wheel. */
    long nanosUntilAlarm() {
        long alarm = nextAlarm;
        return alarm == OresTimerWheel.NO_DEADLINE ? -1 : Math.max(0, alarm - now());
    }

    int outstanding() {
        synchronized (lock) {
            return wheel.size();
        }
    }

    boolean isDriverThread() {
        return Thread.currentThread() == thread;
    }

    /** Caller holds the carrier poll lease, or is the standalone driver. */
    int fireDue() {
        final int fired;
        synchronized (lock) {
            fired = wheel.poll(now(), BATCH, firedHandles, firedActions);
            nextAlarm = wheel.nextDeadlineNanos();
        }
        if (fired == 0) return 0;
        FIRING.set(Boolean.TRUE);
        try {
            Thread current = Thread.currentThread();
            for (int i = 0; i < fired; i++) {
                Runnable action = (Runnable) firedActions[i];
                firedActions[i] = null;
                try {
                    action.run();
                } catch (Throwable failure) {
                    Thread.UncaughtExceptionHandler handler = current.getUncaughtExceptionHandler();
                    if (handler != null) {
                        try {
                            handler.uncaughtException(current, failure);
                        } catch (Throwable ignored) {
                            // A broken failure reporter cannot stop timer processing.
                        }
                    }
                }
            }
        } finally {
            FIRING.remove();
        }
        return fired;
    }

    private void run() {
        for (;;) {
            if (fireDue() > 0) continue;
            final long wakeAt;
            synchronized (lock) {
                wakeAt = nextAlarm;
                // An arm after this publication sees the new limit. A wakeup
                // delivered before park stays pending until the thread parks.
                parkedUntil = wakeAt;
            }
            if (wakeAt == OresTimerWheel.NO_DEADLINE) {
                LockSupport.park(this);
            } else {
                long wait = wakeAt - now();
                if (wait > 0) LockSupport.parkNanos(this, wait);
            }
        }
    }
}
