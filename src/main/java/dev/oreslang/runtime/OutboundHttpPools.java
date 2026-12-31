package dev.oreslang.runtime;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Context-owned pools of clean HTTP/1.1 origin connections
 * (atto-spec language/hosted-http-byte-pool-v1.md).
 *
 * <p>Each origin has one immutable policy, installed by the root before the
 * first request. A connection is leased to one request at a time and comes back
 * only after its response framing was verified complete. Every other outcome
 * closes the socket. Nothing here grants network authority: each request still
 * checks its own permission before it asks for a lease.</p>
 */
final class OutboundHttpPools implements AutoCloseable {
    static final int MAX_ORIGINS = 64;
    static final int MAX_CONNECTIONS = 64;
    static final int MAX_WAITERS = 128;
    static final int MAX_TIMEOUT_MS = 120_000;
    static final int MAX_IDLE_MS = 600_000;
    static final int MAX_AGE_MS = 3_600_000;

    private final Map<String, Pool> pools = new HashMap<>();
    private final OresTimers timers;
    private boolean requested;
    private boolean closed;

    OutboundHttpPools(OresTimers timers) {
        this.timers = Objects.requireNonNull(timers, "timers");
    }

    /** Installs one origin's policy and opens no socket. */
    synchronized void configure(String origin, long maxConnections, long maxWaiters,
            long idleMs, long maxAgeMs, long timeoutMs) {
        String key = originOf(origin);
        requireRange("max_connections", maxConnections, 1, MAX_CONNECTIONS);
        requireRange("max_waiters", maxWaiters, 0, MAX_WAITERS);
        requireRange("idle_ms", idleMs, 1, MAX_IDLE_MS);
        requireRange("max_age_ms", maxAgeMs, idleMs, MAX_AGE_MS);
        requireRange("timeout_ms", timeoutMs, 1, MAX_TIMEOUT_MS);
        if (closed) throw new IllegalStateException("HTTP pool owner is closed");
        if (requested) {
            throw new IllegalStateException(
                    "http.configure_pool must run before the first request");
        }
        if (pools.containsKey(key)) {
            throw new IllegalStateException("HTTP origin already has a pool: " + key);
        }
        if (pools.size() >= MAX_ORIGINS) {
            throw new IllegalStateException("too many configured HTTP origins");
        }
        pools.put(key, new Pool(key, (int) maxConnections, (int) maxWaiters,
                TimeUnit.MILLISECONDS.toNanos(idleMs),
                TimeUnit.MILLISECONDS.toNanos(maxAgeMs),
                TimeUnit.MILLISECONDS.toNanos(timeoutMs)));
    }

    /** The pool for an admitted request, or null when its origin has none. */
    synchronized Pool admit(URI target) {
        requested = true;
        return pools.get(target.getScheme() + "://" + target.getRawAuthority());
    }

    private static String originOf(String origin) {
        URI parsed;
        try {
            parsed = URI.create(Objects.requireNonNull(origin, "origin"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("HTTP pool origin is not a valid URL");
        }
        // Exactly scheme://authority. The request path applies the same
        // authority rule, so a pool can never be reached by a wider name.
        if (parsed.getRawAuthority() == null
                || !origin.equals(parsed.getScheme() + "://" + parsed.getRawAuthority())) {
            throw new IllegalArgumentException(
                    "HTTP pool origin must be exactly scheme://host:port");
        }
        ProxyOutboundLoopback.validateTarget(URI.create(origin + "/"), "GET");
        return origin;
    }

    private static void requireRange(String name, long value, long low, long high) {
        if (value < low || value > high) {
            throw new IllegalArgumentException(
                    "HTTP pool " + name + " must be " + low + ".." + high);
        }
    }

    @Override public void close() {
        List<Pool> closing;
        synchronized (this) {
            closed = true;
            closing = List.copyOf(pools.values());
        }
        closing.forEach(Pool::close);
    }

    /** One live socket together with its reader and its share of the global budget. */
    static final class Connection {
        final SelectorTransportConnection transport;
        final BufferedInputStream input;
        final PinnedHttpTransport.ConnectionLease budget;
        private final long openedAt = System.nanoTime();
        private long idleSince;

        Connection(SelectorTransportConnection transport, BufferedInputStream input,
                PinnedHttpTransport.ConnectionLease budget) {
            this.transport = transport;
            this.input = input;
            this.budget = budget;
        }

        void discard() {
            try {
                transport.close();
            } catch (IOException ignored) {
                // The channel is closed either way; the pool no longer uses it.
            } finally {
                budget.release();
            }
        }
    }

    final class Pool {
        final String origin;
        final long timeoutNanos;
        private final int maxConnections;
        private final int maxWaiters;
        private final long idleNanos;
        private final long maxAgeNanos;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final ArrayDeque<Object> waiters = new ArrayDeque<>();
        /** Most recently used last. */
        private final ArrayDeque<Connection> idle = new ArrayDeque<>();
        /** Leased, opening and idle connections together. */
        private int live;
        private boolean sweepArmed;
        private boolean retired;

        private Pool(String origin, int maxConnections, int maxWaiters,
                long idleNanos, long maxAgeNanos, long timeoutNanos) {
            this.origin = origin;
            this.maxConnections = maxConnections;
            this.maxWaiters = maxWaiters;
            this.idleNanos = idleNanos;
            this.maxAgeNanos = maxAgeNanos;
            this.timeoutNanos = timeoutNanos;
        }

        /**
         * Waits in arrival order for a slot. The result is a clean connection
         * to reuse, or null when the caller holds a slot and must open one.
         * Called on a native-I/O worker, never on an actor carrier.
         */
        Connection lease(long deadlineNanos, BooleanSupplier cancelled) throws IOException {
            lock.lock();
            Object ticket = null;
            try {
                while (true) {
                    if (retired) {
                        throw new RejectedExecutionException("HTTP origin pool is closed");
                    }
                    if (cancelled.getAsBoolean()) {
                        throw new CancellationException("HTTP pool admission cancelled");
                    }
                    long wait = deadlineNanos - System.nanoTime();
                    if (wait <= 0) {
                        throw new SocketTimeoutException("HTTP pool admission deadline expired");
                    }
                    if (ticket == null ? waiters.isEmpty() : waiters.peekFirst() == ticket) {
                        Connection reusable = takeIdle();
                        if (reusable != null) return reusable;
                        if (live < maxConnections) {
                            live++;
                            return null;
                        }
                    }
                    if (ticket == null) {
                        if (waiters.size() >= maxWaiters) {
                            throw new IOException( // An ordinary failure the guest may trap.
                                    "HTTP origin pool waiter limit reached");
                        }
                        ticket = new Object();
                        waiters.addLast(ticket);
                    }
                    try {
                        changed.awaitNanos(wait);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("HTTP pool admission interrupted", interrupted);
                    }
                }
            } finally {
                if (ticket != null) waiters.remove(ticket);
                // The next waiter may now be at the head with a slot free.
                changed.signalAll();
                lock.unlock();
            }
        }

        private Connection takeIdle() {
            long now = System.nanoTime();
            while (!idle.isEmpty()) {
                Connection candidate = idle.removeLast();
                if (!expired(candidate, now) && candidate.transport.quiet()) return candidate;
                live--;
                candidate.discard();
            }
            return null;
        }

        private boolean expired(Connection connection, long now) {
            return now - connection.idleSince >= idleNanos
                    || now - connection.openedAt >= maxAgeNanos;
        }

        /** Returns a connection whose last response ended with verified framing. */
        void giveBack(Connection connection) {
            boolean kept = false;
            lock.lock();
            try {
                long now = System.nanoTime();
                connection.idleSince = now;
                if (!retired && !expired(connection, now)) {
                    idle.addLast(connection);
                    kept = armSweep();
                    if (!kept) idle.removeLast();
                }
                if (!kept) live--;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
            if (!kept) connection.discard();
        }

        /** Gives up a slot whose connection failed to open or is already closed. */
        void giveUp() {
            lock.lock();
            try {
                live--;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** Lets a cancelled waiter notice its cancellation. */
        void wake() {
            lock.lock();
            try {
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** One timer per pool, armed only while something is idle. */
        private boolean armSweep() {
            if (sweepArmed || idle.isEmpty()) return true;
            long now = System.nanoTime();
            long next = Long.MAX_VALUE;
            for (Connection connection : idle) {
                next = Math.min(next, Math.min(
                        idleNanos - (now - connection.idleSince),
                        maxAgeNanos - (now - connection.openedAt)));
            }
            OresFuture<Void> timer;
            try {
                timer = timers.afterNanos(Math.max(1, next));
            } catch (RejectedExecutionException shuttingDown) {
                return false; // An idle socket must always have an expiry.
            }
            sweepArmed = true;
            timer.whenCompleteRuntime((ignored, failure) -> sweep());
            return true;
        }

        private void sweep() {
            List<Connection> expired = new ArrayList<>();
            lock.lock();
            try {
                sweepArmed = false;
                long now = System.nanoTime();
                idle.removeIf(connection -> {
                    if (!expired(connection, now)) return false;
                    expired.add(connection);
                    return true;
                });
                if (!armSweep()) {
                    expired.addAll(idle);
                    idle.clear();
                }
                live -= expired.size();
                if (!expired.isEmpty()) changed.signalAll();
            } finally {
                lock.unlock();
            }
            expired.forEach(Connection::discard);
        }

        private void close() {
            List<Connection> closing;
            lock.lock();
            try {
                retired = true;
                closing = List.copyOf(idle);
                idle.clear();
                live -= closing.size();
                changed.signalAll();
            } finally {
                lock.unlock();
            }
            closing.forEach(Connection::discard);
        }

        int liveConnections() {
            lock.lock();
            try {
                return live;
            } finally {
                lock.unlock();
            }
        }

        int waiting() {
            lock.lock();
            try {
                return waiters.size();
            } finally {
                lock.unlock();
            }
        }
    }
}
