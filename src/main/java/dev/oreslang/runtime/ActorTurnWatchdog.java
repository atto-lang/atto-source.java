package dev.oreslang.runtime;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Independent observer of running scheduler/actor turns.
 *
 * <p>A scheduler carrier cannot reliably diagnose starvation when every carrier
 * is busy. This daemon therefore runs outside the guest dispatcher pools.
 * It may ONLY request cooperation and record an overrun: it never interrupts,
 * suspends, cancels, or re-enters a guest turn. Compiler-lowered resumable
 * safepoints own physical handoff.</p>
 *
 * <p>Leases have unique object identities (not recycled thread or actor ids).
 * Retirement synchronizes with inspection so a retired turn cannot generate
 * a late notice about a replacement turn on a reused carrier.</p>
 *
 * <p>The monitor thread starts with the first turn, not at class load, and it
 * parks while no turn is running instead of waking every scan period. An idle
 * VM therefore has no watchdog thread before its first turn and no periodic
 * wakeups afterwards.</p>
 */
final class ActorTurnWatchdog {
    static final long OVERRUN_NANOS = TimeUnit.MILLISECONDS.toNanos(4);
    /** One slot per thread that has run a turn. A turn then touches only its own slot. */
    private static final Set<Slot> SLOTS = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Slot> SLOT = new ThreadLocal<>();
    private static final AtomicLong OBSERVER_FAILURES = new AtomicLong();
    private static final AtomicLong SCANS = new AtomicLong();
    private static final long SCAN_PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    /** Bounds any missed wakeup; the idle path is otherwise wakeup-free. */
    private static final long IDLE_PARK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final Object START_LOCK = new Object();
    private static volatile Thread monitor;
    /** Set by the monitor just before it parks with no active leases. */
    private static volatile boolean idle;

    private ActorTurnWatchdog() { }

    static Lease enter(Consumer<Lease> onOverrun) {
        Objects.requireNonNull(onOverrun, "onOverrun");
        // Start before registering, so a failed thread start leaks no lease.
        Thread current = monitor;
        if (current == null) current = startMonitor();
        Slot slot = SLOT.get();
        if (slot == null) {
            slot = new Slot();
            SLOTS.add(slot);
            SLOT.set(slot);
        }
        Lease lease = new Lease(onOverrun, slot, firstActive(slot.innermost));
        slot.innermost = lease;
        if (idle) {
            // The lease is published before this read of idle, and the
            // monitor writes idle before looking for leases again, so one
            // side always observes the other.
            LockSupport.unpark(current);
        }
        return lease;
    }

    private static Lease firstActive(Lease lease) {
        while (lease != null && !lease.active) lease = lease.outer;
        return lease;
    }

    /** Whether any turn is running. Also forgets threads that have ended. */
    private static boolean anyActive() {
        boolean found = false;
        for (Slot slot : SLOTS) {
            if (firstActive(slot.innermost) != null) found = true;
            else if (!slot.owner.isAlive()) SLOTS.remove(slot);
        }
        return found;
    }

    /** Threads that the monitor looks at (tests). */
    static int slotCount() {
        return SLOTS.size();
    }

    /** Completed periodic scans (tests use it to prove idle parking). */
    static long scans() {
        return SCANS.get();
    }

    /** True once the monitor thread exists (diagnostics and tests). */
    static long monitorThreadId() {
        Thread thread = monitor;
        return thread == null ? 0 : thread.threadId();
    }

    static boolean monitorStarted() {
        return monitor != null;
    }

    private static Thread startMonitor() {
        synchronized (START_LOCK) {
            Thread existing = monitor;
            if (existing != null) return existing;
            Thread thread = Thread.ofPlatform()
                    .daemon(true)
                    .name("ores-turn-watchdog")
                    .unstarted(ActorTurnWatchdog::monitorLoop);
            thread.start();
            monitor = thread;
            return thread;
        }
    }

    private static void monitorLoop() {
        while (!NativeBuildMode.isolateEnds()) {
            if (!anyActive()) {
                idle = true;
                if (!anyActive()) LockSupport.parkNanos(IDLE_PARK_NANOS);
                idle = false;
                continue;
            }
            LockSupport.parkNanos(SCAN_PERIOD_NANOS);
            scanSafely();
        }
    }

    /** Failed observer callbacks and recoverable monitor errors, never guest exceptions. */
    static long observerFailures() {
        return OBSERVER_FAILURES.get();
    }

    /** A bad observer must never permanently suppress all future scans. */
    private static void scanSafely() {
        SCANS.incrementAndGet();
        try {
            scanAt(System.nanoTime());
        } catch (RuntimeException | AssertionError failure) {
            OBSERVER_FAILURES.incrementAndGet();
        }
    }

    // Package-private for deterministic regression tests; does not run guest work.
    static void scanAt(long nowNanos) {
        for (Slot slot : SLOTS) {
            for (Lease lease = slot.innermost; lease != null; lease = lease.outer) {
                try {
                    lease.inspect(nowNanos);
                } catch (RuntimeException | AssertionError failure) {
                    // The failing lease remains requested and cannot fire twice.
                    // Another actor's lease must still be inspected this tick.
                    OBSERVER_FAILURES.incrementAndGet();
                }
            }
        }
    }

    /** The turns running on one thread, innermost first. Only that thread changes it. */
    private static final class Slot {
        private final Thread owner = Thread.currentThread();
        private volatile Lease innermost;
    }

    static final class Lease implements AutoCloseable {
        private final Slot slot;
        /** The turn that this one is nested in, or null. */
        private final Lease outer;
        private final long startedNanos = System.nanoTime();
        private final Consumer<Lease> onOverrun;
        private final AtomicBoolean requested = new AtomicBoolean();
        private volatile long lastCheckpointNanos = startedNanos;
        /** Written under this lease's lock, so an inspection never overlaps its end. */
        private volatile boolean active = true;

        private Lease(Consumer<Lease> onOverrun, Slot slot, Lease outer) {
            this.onOverrun = onOverrun;
            this.slot = slot;
            this.outer = outer;
        }

        long elapsedNanos(long nowNanos) {
            return Math.max(0L, nowNanos - startedNanos);
        }

        long sinceCheckpointNanos(long nowNanos) {
            return Math.max(0L, nowNanos - lastCheckpointNanos);
        }

        void checkpoint() {
            lastCheckpointNanos = System.nanoTime();
        }

        boolean preemptionRequested() {
            return requested.get();
        }

        private synchronized void inspect(long nowNanos) {
            if (!active || requested.get()
                    || elapsedNanos(nowNanos) < OVERRUN_NANOS) return;
            requested.set(true);
            // The callback is VM-internal, nonblocking accounting only.
            // It must never invoke arbitrary guest code on the monitor thread.
            onOverrun.accept(this);
        }

        @Override
        public void close() {
            synchronized (this) {
                active = false;
            }
            // A lease ended elsewhere, or before one inside it, is skipped and
            // leaves the slot with that thread's next turn.
            if (slot.innermost == this && slot.owner == Thread.currentThread()) {
                slot.innermost = firstActive(outer);
            }
        }
    }
}
