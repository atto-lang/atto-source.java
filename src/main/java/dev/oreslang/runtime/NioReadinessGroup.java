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
import java.util.Comparator;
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
    private final IdentityHashMap<SelectableChannel, List<Watch>> watches =
            new IdentityHashMap<>();
    private final PriorityQueue<Watch> deadlines =
            new PriorityQueue<>(Comparator.comparingLong(watch -> watch.deadlineNanos));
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

    /** Host/test observation only; actor code must never block on this barrier. */
    boolean awaitIdle(long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(unit, "unit");
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        synchronized (lifecycle) {
            while (pending != 0 || !liveTimers.isEmpty()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(lifecycle, left);
            }
            return true;
        }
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
        return watch(channel, interestOps, false, 0);
    }

    OresFuture<Integer> watchDirection(SelectableChannel channel, int interestOps, long deadlineNanos) {
        if (interestOps != SelectionKey.OP_READ && interestOps != SelectionKey.OP_WRITE) {
            throw new IllegalArgumentException("a duplex watch must select one socket direction");
        }
        return watch(channel, interestOps, true, deadlineNanos);
    }

    private OresFuture<Integer> watch(SelectableChannel channel, int interestOps, boolean duplex,
                                      long deadlineNanos) {
        Objects.requireNonNull(channel, "channel");
        if (interestOps == 0
                || (interestOps & channel.validOps()) != interestOps) {
            return OresFuture.failed(new IllegalArgumentException(
                    "invalid NIO readiness interest mask"));
        }

        final Watch watch;
        final Selector wake;
        synchronized (lifecycle) {
            if (closed) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness group is closed"));
            }
            // Ownership is checked before capacity: a duplicate watch is a
            // channel-ownership violation even when the group is saturated
            // (often by that very channel's outstanding watch).
            List<Watch> existing = watches.get(channel);
            if (existing != null && (!duplex || existing.stream().anyMatch(
                    prior -> !prior.duplex || (prior.interestOps & interestOps) != 0))) {
                return OresFuture.failed(new IllegalStateException(
                        "channel already owns an outstanding readiness watch"));
            }
            if (pending >= maxPending) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness watch capacity exhausted"));
            }

            try {
                channel.configureBlocking(false);
                ensureStartedLocked();
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            } catch (RuntimeException | Error failure) {
                return OresFuture.failed(failure);
            }

            watch = new Watch(channel, interestOps, duplex, deadlineNanos);
            if (!enqueueLocked(() -> registerOnReactor(watch))) {
                return OresFuture.failed(new RejectedExecutionException(
                        "NIO readiness command capacity exhausted"));
            }
            watches.computeIfAbsent(channel, ignored -> new ArrayList<>(2)).add(watch);
            if (deadlineNanos != 0) deadlines.add(watch);
            pending++;
            wake = claimCommandWakeLocked();
        }
        wakeup(wake);
        carriers.signalPoller();
        return watch.future;
    }

    /** Settle a runtime deadline on the same carrier that polls socket readiness. */
    OresFuture<Void> afterNanos(long delayNanos) {
        if (delayNanos < 0) throw new IllegalArgumentException("negative timer delay");
        final Selector wake;
        final OresFuture<Void> future;
        synchronized (lifecycle) {
            if (closed) return OresFuture.failed(new RejectedExecutionException("NIO readiness group closed"));
            try {
                ensureStartedLocked();
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            }
            long now = timerNow();
            long deadline = delayNanos >= Long.MAX_VALUE - now ? Long.MAX_VALUE - 1 : now + delayNanos;
            long[] handle = new long[1];
            future = new OresFuture<>(() -> cancelTimer(handle[0]));
            handle[0] = timers.arm(deadline, future);
            if (handle[0] == 0) return OresFuture.failed(new RejectedExecutionException("VM timer capacity exhausted"));
            liveTimers.put(handle[0], future);
            wake = claimCommandWakeLocked();
        }
        wakeup(wake);
        carriers.signalPoller();
        return future;
    }

    private long timerNow() {
        return Math.max(0L, System.nanoTime() - timerOrigin);
    }

    private void cancelTimer(long handle) {
        synchronized (lifecycle) {
            if (!timers.cancel(handle)) return;
            liveTimers.remove(handle);
            lifecycle.notifyAll();
        }
        wake();
        carriers.signalPoller();
    }

    private void expireTimers() {
        final int count;
        synchronized (lifecycle) {
            count = timers.poll(timerNow(), MAX_COMMANDS_PER_POLL, expiredTimerHandles, expiredTimers);
            for (int i = 0; i < count; i++) liveTimers.remove(expiredTimerHandles[i]);
            if (count != 0) lifecycle.notifyAll();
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
                SelectionKey key = watch.channel.keyFor(selector);
                if (key != null && !key.isValid()) {
                    // A continuation can rearm as soon as the old Future settles.
                    // Process cancelled keys before asking Java to register again.
                    selector.selectNow();
                    key = watch.channel.keyFor(selector);
                }
                if (key == null) {
                    key = watch.channel.register(selector, watch.interestOps);
                } else {
                    key.interestOpsOr(watch.interestOps);
                }
                watch.key = key;
            }
        } catch (IOException | CancelledKeyException failure) {
            finish(watch, null, failure);
        } catch (RuntimeException failure) {
            finish(watch, null, failure);
        }
    }

    private void requestCancel(Watch watch) {
        if (retire(watch)) {
            wake();
            carriers.signalPoller();
        }
    }

    @Override
    public boolean hasWork() {
        synchronized (lifecycle) {
            return started && stopped.getCount() != 0 &&
                    (closed || pending != 0 || !liveTimers.isEmpty() || !commands.isEmpty());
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
        Throwable terminal = null;
        try {
            drainCommands();
            processSelected();
            expireWatches();
            expireTimers();
            final boolean block;
            final boolean closing;
            synchronized (lifecycle) {
                closing = closed;
                block = !closing && mayWait && (pending != 0 || !liveTimers.isEmpty()) && commands.isEmpty()
                        && selector.selectedKeys().isEmpty();
                selectArmed = block;
            }
            if (closing) {
                finishCarrierPolling(null);
                return;
            }
            try {
                long untilDeadline = millisUntilDeadline();
                if (block && untilDeadline != 0) {
                    selector.select(untilDeadline < 0 ? 10 : Math.min(10, untilDeadline));
                } else selector.selectNow();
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

    private long millisUntilDeadline() {
        synchronized (lifecycle) {
            Watch next = deadlines.peek();
            long watchLeft = next == null ? Long.MAX_VALUE : next.deadlineNanos - System.nanoTime();
            long timerDeadline = timers.nextDeadlineNanos();
            long timerLeft = timerDeadline == OresTimerWheel.NO_DEADLINE ? Long.MAX_VALUE : timerDeadline - timerNow();
            long left = Math.min(watchLeft, timerLeft);
            if (left == Long.MAX_VALUE) return -1;
            return left <= 0 ? 0 : Math.max(1, TimeUnit.NANOSECONDS.toMillis(left));
        }
    }

    private void expireWatches() {
        for (int count = 0; count < MAX_COMMANDS_PER_POLL; count++) {
            Watch next;
            synchronized (lifecycle) {
                next = deadlines.peek();
                if (next == null || next.deadlineNanos - System.nanoTime() > 0) return;
            }
            finish(next, null, new InterruptedByTimeoutException());
        }
    }

    private void processSelected() {
        Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
        for (int count = 0; count < MAX_READY_KEYS_PER_POLL && keys.hasNext(); count++) {
            SelectionKey key = keys.next();
            keys.remove();
            List<Watch> selected;
            synchronized (lifecycle) {
                List<Watch> current = watches.get(key.channel());
                selected = current == null ? List.of() : List.copyOf(current);
            }
            if (selected.isEmpty()) {
                key.cancel();
                continue;
            }
            try {
                int ready = key.readyOps();
                for (Watch watch : selected) {
                    int mask = ready & watch.interestOps;
                    if (watch.key == key && mask != 0) finish(watch, mask, null);
                }
            } catch (CancelledKeyException failure) {
                for (Watch watch : selected) {
                    if (watch.key == key) finish(watch, null, failure);
                }
            }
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
            if (watch.deadlineNanos != 0) deadlines.remove(watch);
            List<Watch> related = watches.get(watch.channel);
            if (related != null && related.remove(watch)) {
                if (related.isEmpty()) watches.remove(watch.channel);
                SelectionKey key = watch.key;
                if (key != null && key.isValid()) {
                    try {
                        int before = key.interestOpsAnd(~watch.interestOps);
                        if ((before & ~watch.interestOps) == 0) key.cancel();
                    } catch (CancelledKeyException ignored) {
                        // The descriptor closed concurrently.
                    }
                }
                pending--;
                if (pending < 0) {
                    pending = 0;
                    throw new IllegalStateException(
                            "NIO readiness pending accounting underflow");
                }
                lifecycle.notifyAll();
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
            watches.clear();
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
        for (List<Watch> channel : watches.values()) all.addAll(channel);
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
            watches.clear();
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
            SelectionKey key = watch.key;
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

    private final class Watch {
        final SelectableChannel channel;
        final int interestOps;
        final boolean duplex;
        final long deadlineNanos;
        final AtomicBoolean retired = new AtomicBoolean();
        final OresFuture<Integer> future;
        volatile SelectionKey key;

        Watch(SelectableChannel channel, int interestOps, boolean duplex, long deadlineNanos) {
            this.channel = channel;
            this.interestOps = interestOps;
            this.duplex = duplex;
            this.deadlineNanos = deadlineNanos;
            this.future = new OresFuture<>(() -> requestCancel(this));
        }
    }
}
