package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.InterruptedByTimeoutException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * VM-owned, one-shot NIO readiness domain.
 *
 * <p>The group is deliberately lazy: construction opens no selector. The
 * production VM polls on its existing CONTROL carriers. Reactor code only
 * settles OresFuture values; it never runs guest code,
 * actor turns, or CONTROL callbacks inline.</p>
 *
 * <p>A {@linkplain #watchKept kept} channel stays registered between watches, and its read
 * interest stays armed in the kernel. The next read watch then costs no system call and no
 * wakeup. Readiness that arrives with no watch to take it disarms the interest again. The
 * owner of a kept channel calls {@link #closed} once it has closed it.</p>
 *
 * <p>Each channel has one exclusive watch or distinct duplex read and write watches. Admission
 * and the cross-thread command queue are bounded. Cancellation revokes the
 * watch before ordinary Future cancellation callbacks are delivered, and close
 * fences new work before waking the selector and awaiting physical retirement.</p>
 */
final class NioReadinessGroup implements AutoCloseable, LocalityCarrierPool.CarrierPoller {
    private static final int DEFAULT_MAX_PENDING = 4_096;
    private static final int DEFAULT_COMMAND_CAPACITY = 4_096;
    private static final int MAX_COMMANDS_PER_POLL = 64;
    private static final int MAX_READY_KEYS_PER_POLL = 64;

    private final Object lifecycle = new Object();
    private final int maxPending;
    private final int commandCapacity;
    private final LocalityCarrierPool carriers;
    private final boolean ownsCarriers;
    private static final long MAX_SELECT_MILLIS = 10;

    private final IdentityHashMap<SelectableChannel, Interest> interests =
            new IdentityHashMap<>();
    /** One entry per channel. It may be earlier than the channel's next deadline, never later. */
    private final PriorityQueue<Interest> deadlines =
            new PriorityQueue<>((a, b) -> Long.signum(a.queuedDeadline - b.queuedDeadline));
    private final long timerOrigin = System.nanoTime();
    private final OresTimerWheel<OresFuture<Void>> timers =
            new OresTimerWheel<>(64, 65_536, 1_000_000L, 0L);
    private final Map<Long, OresFuture<Void>> liveTimers = new HashMap<>();
    private final long[] expiredTimerHandles = new long[MAX_COMMANDS_PER_POLL];
    private final Object[] expiredTimers = new Object[MAX_COMMANDS_PER_POLL];
    private final ArrayDeque<Runnable> commands = new ArrayDeque<>();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicInteger liveReactors = new AtomicInteger();

    private Selector selector;
    private int pending;
    private boolean started;
    private boolean closed;
    // Guarded by lifecycle. A blocking select has been committed, not
    // necessarily entered; Selector.wakeup is sticky across that gap.
    private boolean selectArmed;
    /** When the committed select returns by itself. Guarded by lifecycle. */
    private long selectUntil;
    /** A closed channel keeps its descriptor until the next select. Guarded by lifecycle. */
    private boolean retiringKeys;
    private int idleWaiters;
    private volatile long polls;

    NioReadinessGroup() {
        this(DEFAULT_MAX_PENDING, DEFAULT_COMMAND_CAPACITY);
    }

    NioReadinessGroup(int maxPending, int commandCapacity) {
        this(maxPending, commandCapacity, new LocalityCarrierPool(1, Math.max(1, commandCapacity),
                runnable -> Thread.ofPlatform().daemon(true).name("ores-nio-host-carrier").unstarted(runnable)), true);
    }

    NioReadinessGroup(LocalityCarrierPool carriers) {
        this(DEFAULT_MAX_PENDING, DEFAULT_COMMAND_CAPACITY, Objects.requireNonNull(carriers), false);
    }

    private NioReadinessGroup(int maxPending, int commandCapacity, LocalityCarrierPool carriers, boolean ownsCarriers) {
        if (maxPending < 1 || commandCapacity < 1) {
            throw new IllegalArgumentException("NIO readiness bounds must be positive");
        }
        this.maxPending = maxPending;
        this.commandCapacity = commandCapacity;
        this.carriers = carriers;
        this.ownsCarriers = ownsCarriers;
        carriers.installPoller(this);
    }

    private volatile boolean topologyPollFailed;
    record TopologySnapshot(int watches, int timers, int commands, int reactors, boolean failed) {}
    TopologySnapshot topologySnapshot() {
        synchronized (lifecycle) {
            return new TopologySnapshot(pending, liveTimers.size(), commands.size(), liveReactors.get(), topologyPollFailed);
        }
    }

    int reactorCount() {
        // Count the live selector domain; the polling lease may move among
        // existing carriers and never creates an additional VM thread.
        return liveReactors.get();
    }

    int pendingCount() {
        synchronized (lifecycle) {
            return pending;
        }
    }

    /** Completed polls. Host and test observation only. */
    long polls() { return polls; }

    /** Channels the reactor still knows, kept ones included. Host and test observation only. */
    int channelCount() {
        synchronized (lifecycle) {
            return interests.size();
        }
    }

    /** Host/test observation only; actor code must never block on this barrier. */
    boolean awaitIdle(long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(unit, "unit");
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        synchronized (lifecycle) {
            idleWaiters++;
            try {
                while (pending != 0 || !liveTimers.isEmpty()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return false;
                    TimeUnit.NANOSECONDS.timedWait(lifecycle, left);
                }
            } finally { idleWaiters--; }
            return true;
        }
    }

    private void noteRetiredLocked() {
        if (idleWaiters != 0) lifecycle.notifyAll();
    }

    boolean isClosed() {
        synchronized (lifecycle) {
            return closed;
        }
    }

    /**
     * Register a one-shot readiness watch.
     *
     * <p>The returned Future is completed with the ready operation mask. A
     * second watch for the same channel is rejected until the first retires.
     * This keeps channel ownership explicit and prevents two runtime domains
     * from racing SelectionKey interest changes.</p>
     */
    OresFuture<Integer> watch(SelectableChannel channel, int interestOps) {
        return watch(channel, interestOps, false, false, 0);
    }

    OresFuture<Integer> watchDirection(SelectableChannel channel, int interestOps, long deadlineNanos) {
        if (interestOps != SelectionKey.OP_READ && interestOps != SelectionKey.OP_WRITE
                && interestOps != SelectionKey.OP_CONNECT) {
            throw new IllegalArgumentException("a duplex watch must select one socket direction");
        }
        return watch(channel, interestOps, true, false, deadlineNanos);
    }

    /** A directional watch whose channel stays registered until {@link #closed}. */
    OresFuture<Integer> watchKept(SelectableChannel channel, int interestOps, long deadlineNanos) {
        if (interestOps != SelectionKey.OP_READ && interestOps != SelectionKey.OP_WRITE
                && interestOps != SelectionKey.OP_CONNECT) {
            throw new IllegalArgumentException("a duplex watch must select one socket direction");
        }
        return watch(channel, interestOps, true, true, deadlineNanos);
    }

    /** The owner closed a kept channel. Lets the selector give up its descriptor. */
    void closed(SelectableChannel channel) {
        final Selector wake;
        synchronized (lifecycle) {
            Interest interest = interests.get(channel);
            if (interest == null || closed) return;
            interest.kept = false;
            if (interest.watches.isEmpty()) forgetLocked(interest);
            if (interest.key == null) return;
            interest.key.cancel();
            retiringKeys = true;
            wake = claimCommandWakeLocked();
        }
        wakeup(wake);
        carriers.signalPoller();
    }

    private void forgetLocked(Interest interest) {
        interests.remove(interest.channel);
        if (interest.queued) {
            deadlines.remove(interest);
            interest.queued = false;
        }
    }

    private void queueDeadlineLocked(Interest interest, long deadlineNanos) {
        if (interest.queued) {
            if (deadlineNanos - interest.queuedDeadline >= 0) return;
            deadlines.remove(interest);
        }
        interest.queuedDeadline = deadlineNanos;
        interest.queued = true;
        deadlines.add(interest);
    }

    /** True when no carrier is responsible for polling yet. */
    private boolean unpolledLocked() {
        return pending == 0 && liveTimers.isEmpty() && commands.isEmpty() && !retiringKeys;
    }

    private OresFuture<Integer> watch(SelectableChannel channel, int interestOps, boolean duplex,
                                      boolean keep, long deadlineNanos) {
        Objects.requireNonNull(channel, "channel");
        if (interestOps == 0
                || (interestOps & channel.validOps()) != interestOps) {
            return OresFuture.failed(new IllegalArgumentException(
                    "invalid NIO readiness interest mask"));
        }

        final Watch watch;
        final Selector wake;
        final boolean signal;
        synchronized (lifecycle) {
            if (closed) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness group is closed"));
            }
            // Ownership is checked before capacity: a duplicate watch is a
            // channel-ownership violation even when the group is saturated
            // (often by that very channel's outstanding watch).
            Interest interest = interests.get(channel);
            if (interest != null && interest.conflicts(duplex, interestOps)) {
                return OresFuture.failed(new IllegalStateException(
                        "channel already owns an outstanding readiness watch"));
            }
            if (pending >= maxPending) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness watch capacity exhausted"));
            }

            try {
                if (channel.isBlocking()) channel.configureBlocking(false);
                ensureStartedLocked();
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            } catch (RuntimeException | Error failure) {
                return OresFuture.failed(failure);
            }

            signal = unpolledLocked();
            if (interest == null) interest = new Interest(channel);
            watch = new Watch(interest, interestOps, duplex, deadlineNanos);
            // The kernel already reports this direction, so the reactor needs no command.
            boolean armed = interest.armed(interestOps);
            if (!armed && !enqueueLocked(() -> registerOnReactor(watch))) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness command capacity exhausted"));
            }
            if (interest.watches.isEmpty()) interests.put(channel, interest);
            interest.kept |= keep;
            interest.watches.add(watch);
            if (deadlineNanos != 0) queueDeadlineLocked(interest, deadlineNanos);
            pending++;
            wake = !armed || deadlineNanos != 0 && deadlineNanos - selectUntil < 0
                    ? claimCommandWakeLocked() : null;
        }
        wakeup(wake);
        if (signal || wake != null) carriers.signalPoller();
        return watch.future;
    }

    /** Settle a runtime deadline on the same carrier that polls socket readiness. */
    OresFuture<Void> afterNanos(long delayNanos) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        final Selector wake;
        final OresFuture<Void> future;
        final boolean signal;
        synchronized (lifecycle) {
            if (closed) return OresFuture.failed(new RejectedExecutionException("NIO readiness group closed"));
            try {
                ensureStartedLocked();
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            }
            long now = timerNow();
            long deadline = delayNanos >= Long.MAX_VALUE - now ? Long.MAX_VALUE - 1 : now + delayNanos;
            signal = unpolledLocked();
            long[] handle = new long[1];
            future = new OresFuture<>(() -> cancelTimer(handle[0]));
            handle[0] = timers.arm(deadline, future);
            if (handle[0] == 0) return OresFuture.failed(new RejectedExecutionException("VM timer capacity exhausted"));
            liveTimers.put(handle[0], future);
            // A select that ends before this deadline computes the next wait itself.
            wake = deadline + timerOrigin - selectUntil < 0 ? claimCommandWakeLocked() : null;
        }
        wakeup(wake);
        if (signal || wake != null) carriers.signalPoller();
        return future;
    }

    private long timerNow() {
        return Math.max(0L, System.nanoTime() - timerOrigin);
    }

    private void cancelTimer(long handle) {
        synchronized (lifecycle) {
            if (!timers.cancel(handle)) return;
            liveTimers.remove(handle);
            noteRetiredLocked();
        }
        // No wakeup: a select never waits longer because a timer went away.
    }

    private void expireTimers() {
        final int count;
        synchronized (lifecycle) {
            count = timers.poll(timerNow(), MAX_COMMANDS_PER_POLL, expiredTimerHandles, expiredTimers);
            for (int i = 0; i < count; i++) liveTimers.remove(expiredTimerHandles[i]);
            if (count != 0) noteRetiredLocked();
        }
        for (int i = 0; i < count; i++) {
            @SuppressWarnings("unchecked")
            OresFuture<Void> timer = (OresFuture<Void>) expiredTimers[i];
            expiredTimers[i] = null;
            timer.completeFromRuntime(null);
        }
    }

    private List<OresFuture<Void>> retireTimersLocked() {
        List<OresFuture<Void>> snapshot = new ArrayList<>(liveTimers.values());
        for (long handle : liveTimers.keySet()) timers.cancel(handle);
        liveTimers.clear();
        return snapshot;
    }

    private void ensureStartedLocked() throws IOException {
        if (started) return;
        Selector opened = Selector.open();
        selector = opened;
        started = true;
        liveReactors.incrementAndGet();
        try {
            if (ownsCarriers) carriers.prestartAll();
        } catch (RuntimeException | Error failure) {
            started = false;
            selector = null;
            closed = true;
            liveReactors.decrementAndGet();
            stopped.countDown();
            try {
                opened.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private boolean enqueueLocked(Runnable command) {
        if (commands.size() >= commandCapacity) return false;
        commands.addLast(command);
        return true;
    }

    /** Called only after command publication under lifecycle. */
    private Selector claimCommandWakeLocked() {
        if (!selectArmed) return null;
        selectArmed = false;
        return selector;
    }

    private void registerOnReactor(Watch watch) {
        try {
            synchronized (lifecycle) {
                if (closed || watch.retired.get()) return;
                SelectableChannel channel = watch.interest.channel;
                SelectionKey key = channel.keyFor(selector);
                if (key != null && !key.isValid()) {
                    // A continuation can rearm as soon as the old Future settles.
                    // Process cancelled keys before asking Java to register again.
                    selector.selectNow();
                    key = channel.keyFor(selector);
                }
                if (key == null) {
                    key = channel.register(selector, watch.interestOps);
                } else {
                    key.interestOpsOr(watch.interestOps);
                }
                watch.interest.key = key;
            }
        } catch (IOException | CancelledKeyException failure) {
            finish(watch, null, failure);
        } catch (RuntimeException failure) {
            finish(watch, null, failure);
        }
    }

    private void requestCancel(Watch watch) {
        if (!retire(watch)) return;
        final Selector wake;
        synchronized (lifecycle) {
            // The owner of a kept channel reports its close. Any other key is now
            // cancelled, and only a select gives up its descriptor.
            if (watch.interest.kept) return;
            retiringKeys = true;
            wake = claimCommandWakeLocked();
        }
        wakeup(wake);
        carriers.signalPoller();
    }

    @Override
    public boolean hasWork() {
        synchronized (lifecycle) {
            return started && stopped.getCount() != 0 &&
                    (closed || pending != 0 || !liveTimers.isEmpty() || !commands.isEmpty() || retiringKeys);
        }
    }

    @Override
    public void wake() {
        Selector active;
        synchronized (lifecycle) { active = selector; }
        wakeup(active);
    }

    /** One bounded poll on a carrier. The pool's polling lease excludes peers. */
    @Override
    public void poll(boolean mayWait) {
        OresVM.runAsNioWorker(() -> pollOnCarrier(mayWait));
    }

    private void pollOnCarrier(boolean mayWait) {
        if (!hasWork()) return;
        polls++; // Only the holder of the polling lease writes this.
        Throwable terminal = null;
        try {
            drainCommands();
            processSelected();
            expireWatches();
            expireTimers();
            final boolean closing;
            long waitMillis = 0;
            synchronized (lifecycle) {
                closing = closed;
                if (!closing && mayWait && (pending != 0 || !liveTimers.isEmpty()) && commands.isEmpty()
                        && !retiringKeys && selector.selectedKeys().isEmpty()) {
                    long left = millisUntilDeadlineLocked();
                    waitMillis = left < 0 ? MAX_SELECT_MILLIS : Math.min(MAX_SELECT_MILLIS, left);
                }
                retiringKeys = false;
                selectArmed = waitMillis != 0;
                if (selectArmed) selectUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            }
            if (closing) {
                finishCarrierPolling(null);
                return;
            }
            try {
                if (waitMillis != 0) selector.select(waitMillis);
                else selector.selectNow();
            } finally {
                synchronized (lifecycle) { selectArmed = false; }
            }
            processSelected();
            expireWatches();
            expireTimers();
        } catch (IOException | RuntimeException | Error failure) {
            terminal = failure;
        }
        if (terminal != null || isClosed()) finishCarrierPolling(terminal);
        if (terminal instanceof VirtualMachineError fatal) throw fatal;
        if (terminal instanceof ThreadDeath fatal) throw fatal;
    }

    private void finishCarrierPolling(Throwable terminal) {
        if (stopped.getCount() == 0) return;
        if (terminal != null) { topologyPollFailed = true; failAllFromReactor(terminal); }
        else retireAllFromReactor();
        try {
            selector.close();
        } catch (IOException failure) {
            topologyPollFailed = true;
            if (terminal != null) terminal.addSuppressed(failure);
        } finally {
            liveReactors.decrementAndGet();
            stopped.countDown();
            if (ownsCarriers) carriers.shutdown();
        }
    }

    private void drainCommands() {
        for (int i = 0; i < MAX_COMMANDS_PER_POLL; i++) {
            Runnable command;
            synchronized (lifecycle) {
                command = commands.pollFirst();
            }
            if (command == null) return;
            command.run();
        }
    }

    private long millisUntilDeadlineLocked() {
        Interest next = deadlines.peek();
        long watchLeft = next == null ? Long.MAX_VALUE : next.queuedDeadline - System.nanoTime();
        long timerDeadline = timers.nextDeadlineNanos();
        long timerLeft = timerDeadline == OresTimerWheel.NO_DEADLINE ? Long.MAX_VALUE : timerDeadline - timerNow();
        long left = Math.min(watchLeft, timerLeft);
        if (left == Long.MAX_VALUE) return -1;
        return left <= 0 ? 0 : Math.max(1, TimeUnit.NANOSECONDS.toMillis(left));
    }

    private void expireWatches() {
        for (int count = 0; count < MAX_COMMANDS_PER_POLL; count++) {
            List<Watch> expired = null;
            synchronized (lifecycle) {
                Interest next = deadlines.peek();
                long now = System.nanoTime();
                if (next == null || next.queuedDeadline - now > 0) return;
                deadlines.poll();
                next.queued = false;
                // The entry may belong to a watch that has retired since.
                for (Watch watch : next.watches) {
                    if (watch.deadlineNanos == 0) continue;
                    if (watch.deadlineNanos - now > 0) queueDeadlineLocked(next, watch.deadlineNanos);
                    else (expired == null ? expired = new ArrayList<>(2) : expired).add(watch);
                }
            }
            if (expired != null)
                for (Watch watch : expired) finish(watch, null, new InterruptedByTimeoutException());
        }
    }

    private void processSelected() {
        Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
        for (int count = 0; count < MAX_READY_KEYS_PER_POLL && keys.hasNext(); count++) {
            SelectionKey key = keys.next();
            keys.remove();
            Watch first = null;
            Watch second = null;
            int firstMask = 0;
            int secondMask = 0;
            CancelledKeyException failure = null;
            synchronized (lifecycle) {
                Interest interest = interests.get(key.channel());
                if (interest == null) {
                    key.cancel();
                    retiringKeys = true;
                    continue;
                }
                if (interest.key != key) continue;
                int ready;
                try { ready = key.readyOps(); }
                catch (CancelledKeyException cancelled) {
                    failure = cancelled;
                    ready = -1;
                }
                // One exclusive watch, or one per direction. CONNECT never meets READ or WRITE.
                int unclaimed = ready;
                for (Watch watch : interest.watches) {
                    int mask = ready & watch.interestOps;
                    if (mask == 0) continue;
                    unclaimed &= ~mask;
                    if (first == null) { first = watch; firstMask = mask; }
                    else if (second == null) { second = watch; secondMask = mask; }
                }
                if (failure == null && unclaimed != 0) {
                    // Nobody waits for this. Level-triggered readiness would spin.
                    try { key.interestOpsAnd(~unclaimed); }
                    catch (CancelledKeyException closing) { /* The descriptor closed concurrently. */ }
                }
            }
            if (first != null) finish(first, failure == null ? firstMask : null, failure);
            if (second != null) finish(second, failure == null ? secondMask : null, failure);
        }
    }

    private void finish(Watch watch, Integer ready, Throwable failure) {
        if (!retire(watch)) return;
        if (failure == null) {
            watch.future.completeFromRuntime(ready);
        } else {
            watch.future.failFromRuntime(failure);
        }
    }

    private boolean retire(Watch watch) {
        synchronized (lifecycle) {
            if (!watch.retired.compareAndSet(false, true)) return false;
            Interest interest = watch.interest;
            if (interest.watches.remove(watch)) {
                SelectionKey key = interest.key;
                // A kept channel leaves its read interest armed for the next watch.
                int disarm = interest.kept ? watch.interestOps & ~SelectionKey.OP_READ : watch.interestOps;
                if (key != null && disarm != 0) {
                    try {
                        int before = key.interestOpsAnd(~disarm);
                        if (!interest.kept && (before & ~disarm) == 0) key.cancel();
                    } catch (CancelledKeyException ignored) {
                        // The descriptor closed concurrently.
                    }
                }
                if (!interest.kept && interest.watches.isEmpty()) forgetLocked(interest);
                pending--;
                if (pending < 0) {
                    pending = 0;
                    throw new IllegalStateException(
                            "NIO readiness pending accounting underflow");
                }
                noteRetiredLocked();
            }
        }
        return true;
    }

    private void failAllFromReactor(Throwable failure) {
        Snapshot snapshot = snapshotAndFence();
        for (OresFuture<Void> timer : snapshot.timers()) timer.failFromRuntime(failure);
        for (Watch watch : snapshot.watches()) {
            if (watch.retired.compareAndSet(false, true) && !watch.future.isDone()) {
                watch.future.failFromRuntime(failure);
            }
        }
    }

    private void retireAllFromReactor() {
        Snapshot snapshot = snapshotAndFence();
        RejectedExecutionException closedFailure =
                new RejectedExecutionException("NIO readiness group closed");
        for (OresFuture<Void> timer : snapshot.timers()) timer.failFromRuntime(closedFailure);
        for (Watch watch : snapshot.watches()) {
            if (watch.retired.compareAndSet(false, true) && !watch.future.isDone()) {
                watch.future.failFromRuntime(closedFailure);
            }
        }
    }

    private record Snapshot(List<Watch> watches, List<OresFuture<Void>> timers) { }

    private Snapshot snapshotAndFence() {
        synchronized (lifecycle) {
            closed = true;
            selectArmed = false;
            List<Watch> snapshot = allWatchesLocked();
            interests.clear();
            pending = 0;
            commands.clear();
            deadlines.clear();
            List<OresFuture<Void>> retiredTimers = retireTimersLocked();
            lifecycle.notifyAll();
            return new Snapshot(snapshot, retiredTimers);
        }
    }

    private List<Watch> allWatchesLocked() {
        List<Watch> all = new ArrayList<>(pending);
        for (Interest interest : interests.values()) all.addAll(interest.watches);
        return all;
    }

    private static void wakeup(Selector selector) {
        if (selector == null) return;
        try {
            selector.wakeup();
        } catch (ClosedSelectorException ignored) {
            // Close/fatal teardown owns the terminal Future settlement.
        }
    }

    @Override
    public void close() {
        final List<Watch> snapshot;
        final List<OresFuture<Void>> retiredTimers;
        final Selector wake;
        final boolean neverStarted;
        synchronized (lifecycle) {
            if (closed) return;
            closed = true;
            selectArmed = false;
            snapshot = allWatchesLocked();
            interests.clear();
            pending = 0;
            commands.clear();
            deadlines.clear();
            retiredTimers = retireTimersLocked();
            wake = selector;
            neverStarted = !started;
            lifecycle.notifyAll();
        }

        RejectedExecutionException failure =
                new RejectedExecutionException("NIO readiness group closed");
        for (OresFuture<Void> timer : retiredTimers) timer.failFromRuntime(failure);
        for (Watch watch : snapshot) {
            SelectionKey key = watch.interest.key;
            if (key != null) key.cancel();
            if (watch.retired.compareAndSet(false, true) && !watch.future.isDone()) {
                watch.future.failFromRuntime(failure);
            }
        }

        if (neverStarted) {
            stopped.countDown();
            if (ownsCarriers) carriers.shutdown();
        }
        wakeup(wake);
        if (!neverStarted) carriers.signalPoller();
    }

    boolean awaitStopped(long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(unit, "unit");
        long started = System.nanoTime();
        if (!stopped.await(timeout, unit)) return false;
        if (!ownsCarriers) return true;
        long remaining = unit.toNanos(timeout) - (System.nanoTime() - started);
        return carriers.awaitTermination(Math.max(0, remaining), TimeUnit.NANOSECONDS);
    }

    /** What the reactor knows about one channel. Guarded by lifecycle. */
    private static final class Interest {
        final SelectableChannel channel;
        final ArrayList<Watch> watches = new ArrayList<>(2);
        volatile SelectionKey key;
        /** Stays registered without a watch, until its owner reports the close. */
        boolean kept;
        boolean queued;
        long queuedDeadline;

        Interest(SelectableChannel channel) { this.channel = channel; }

        boolean conflicts(boolean duplex, int interestOps) {
            for (Watch prior : watches)
                if (!duplex || !prior.duplex || (prior.interestOps & interestOps) != 0) return true;
            return false;
        }

        boolean armed(int interestOps) {
            SelectionKey current = key;
            if (current == null) return false;
            try { return (current.interestOps() & interestOps) == interestOps; }
            catch (CancelledKeyException closing) { return false; }
        }
    }

    private final class Watch {
        final Interest interest;
        final int interestOps;
        final boolean duplex;
        final long deadlineNanos;
        final AtomicBoolean retired = new AtomicBoolean();
        final OresFuture<Integer> future;

        Watch(Interest interest, int interestOps, boolean duplex, long deadlineNanos) {
            this.interest = interest;
            this.interestOps = interestOps;
            this.duplex = duplex;
            this.deadlineNanos = deadlineNanos;
            this.future = new OresFuture<>(() -> requestCancel(this));
        }
    }
}
