package dev.oreslang.runtime;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Internal host primitives. Guest admission and capability proofs remain separate. */
final class AsyncPrimitives {
    private AsyncPrimitives() {}

    /** Local to one exclusive turn. */
    static final class OnceCell<T> {
        private boolean busy;
        private T value;
        T getOrInit(Supplier<T> init) {
            if (value != null) return value;
            if (busy) throw new IllegalStateException("recursive initialization");
            busy = true;
            try { return value = Objects.requireNonNull(init.get()); }
            finally { busy = false; }
        }
    }

    /** Contending callers receive busy and must yield outside this synchronous API. */
    static final class OnceLock<T> {
        private final AtomicBoolean busy = new AtomicBoolean();
        private volatile T value;
        T tryInit(Supplier<T> init) {
            if (value != null) return value;
            if (!busy.compareAndSet(false, true)) throw new RejectedExecutionException("busy");
            try {
                if (value == null) value = Objects.requireNonNull(init.get());
                return value;
            } finally { busy.set(false); }
        }
    }

    /** The owning scheduler supplies unforgeable domain and logical-task identities.
     * A successful claim gives its caller the sole retirement token. Waiters
     * receive cancellable independent receipts. No guest callback under a lock.
     */
    static final class AsyncOnceCell<T> {
        record Claim<T>(Object token, OresFuture<T> receipt) {}
        // Detach the entire queue before notification. The gate protects only
        // runtime bookkeeping, never initializer execution or future completion.
        private final Object gate = new Object();
        private Object token, owner;
        private T published;
        private boolean closed;
        private LinkedHashSet<OresFuture<T>> waiters = new LinkedHashSet<>();
        private final Object domain;
        private final int limit;
        AsyncOnceCell(Object domain, int limit) {
            this.domain = Objects.requireNonNull(domain);
            if (limit < 1 || limit > 65536) throw new IllegalArgumentException();
            this.limit = limit;
        }
        Claim<T> enter(Object callerDomain, Object task) {
            if (domain != callerDomain) throw new SecurityException();
            Objects.requireNonNull(task);
            synchronized (gate) {
                if (closed) throw new IllegalStateException("retired");
                if (published != null) return new Claim<>(null, OresFuture.completed(published));
                if (owner == task) throw new IllegalStateException("recursive initialization");
                if (token == null) {
                    token = new Object();
                    owner = task;
                    return new Claim<>(token, null);
                }
                if (waiters.size() >= limit) throw new RejectedExecutionException("waiter quota");
                AtomicReference<OresFuture<T>> ref = new AtomicReference<>();
                OresFuture<T> waiter = new OresFuture<>(() -> {
                    synchronized (gate) { waiters.remove(ref.get()); }
                });
                ref.set(waiter);
                waiters.add(waiter);
                return new Claim<>(null, waiter);
            }
        }
        // Attach only to a scheduler-owned initializer. The terminal receipt
        // includes physical retirement and preserves authenticated cancellation.
        OresFuture<T> initialize(Object callerDomain, TaskGroup<T> group,
                            Supplier<OresScheduler.Task<T>> initializer) {
            Object owner = Objects.requireNonNull(OresScheduler.currentTaskDomain());
            if (group.scheduler != OresScheduler.requireCurrent()) throw new SecurityException();
            Claim<T> claim = enter(callerDomain, owner);
            if (claim.token == null) return claim.receipt;
            TaskHandle<T> task;
            try {
                OresScheduler.Task<T> body = Objects.requireNonNull(initializer.get());
                // Bind recursion detection to the running initializer before
                // its first user instruction. Preserve cleanup-aware delivery.
                OresScheduler.Task<T> wrapped = resume -> {
                    if (resume.initial()) {
                        synchronized (gate) {
                            if (token != claim.token) throw new IllegalStateException("retired");
                            this.owner = OresScheduler.currentTaskDomain();
                        }
                    }
                    return body.resume(resume);
                };
                task = group.start(body instanceof OresScheduler.CleanupAwareTask<?>
                        ? (OresScheduler.CleanupAwareTask<T>) wrapped::resume : wrapped);
            } catch (RuntimeException | Error failure) {
                retired(claim.token, null, failure);
                throw failure;
            }
            OresFuture<T> observer = new OresFuture<>(() -> task.cancel("initializer cancelled"));
            task.getDone().whenCompleteRuntime((outcome, error) -> {
                if (error != null || !task.cleanupFailures().join().isEmpty()) {
                    invalidate();
                    observer.failFromRuntime(error != null ? error : task.cleanupFailures().join().getFirst());
                } else if (outcome instanceof TaskHandle.Success<T> ok && ok.value() != null) {
                    if (retired(claim.token, ok.value(), null)) observer.completeFromRuntime(ok.value());
                    else observer.cancel(false);
                } else if (outcome instanceof TaskHandle.Cancelled<T>) {
                    finish(claim.token, null, null, true);
                    observer.cancel(false);
                } else {
                    Throwable cause = outcome instanceof TaskHandle.Failed<T> bad
                            ? bad.failure() : new IllegalStateException("null initializer");
                    retired(claim.token, null, cause);
                    observer.failFromRuntime(cause);
                }
            });
            return observer;
        }
        // Trusted scheduler calls only after physical retirement. Failure permits retry.
        boolean retired(Object token, T value, Throwable failure) {
            Objects.requireNonNull(token);
            if ((value == null) == (failure == null)) throw new IllegalArgumentException();
            return finish(token, value, failure, false);
        }
        private boolean finish(Object token, T value, Throwable failure, boolean cancelled) {
            LinkedHashSet<OresFuture<T>> pending;
            synchronized (gate) {
                if (this.token != token) return false;
                pending = waiters;
                waiters = new LinkedHashSet<>();
                this.token = owner = null;
                published = value;
            }
            for (OresFuture<T> w : pending) {
                if (cancelled) w.cancel(false);
                else if (failure == null) w.completeFromRuntime(value);
                else w.failFromRuntime(failure);
            }
            return true;
        }
        void invalidate() {
            LinkedHashSet<OresFuture<T>> pending;
            synchronized (gate) {
                if (closed) return;
                closed = true;
                token = owner = null;
                published = null;
                pending = waiters;
                waiters = new LinkedHashSet<>();
            }
            for (OresFuture<T> w : pending) w.cancel(false);
        }
    }

    static final class OneShot<T> {
        private final OresFuture<T> result = new OresFuture<>();
        private final AtomicBoolean taken = new AtomicBoolean();
        boolean send(T value) { return result.completeFromRuntime(value); }
        OresFuture<T> receive() {
            if (!taken.compareAndSet(false, true)) throw new IllegalStateException("consumed");
            return result;
        }
        boolean close() { return result.cancel(false); }
    }

    static final class TaskGroup<T> implements AutoCloseable {
        private final TaskScope scope;
        private final OresScheduler scheduler;
        private final AtomicInteger slots;
        TaskGroup(OresScheduler scheduler, int limit) {
            if (limit < 1 || limit > 65536) throw new IllegalArgumentException();
            this.scheduler = scheduler;
            slots = new AtomicInteger(limit);
            scope = scheduler.newTaskScope();
            scope.cancelSiblingsOnFailure(true);
        }
        TaskHandle<T> start(OresScheduler.Task<T> task) {
            if (slots.getAndUpdate(n -> n == 0 ? 0 : n - 1) == 0)
                throw new RejectedExecutionException("group capacity");
            TaskHandle<T> child;
            try { child = scope.startTask(task); }
            catch (RuntimeException | Error failure) { slots.incrementAndGet(); throw failure; }
            child.getDone().whenCompleteRuntime((v, e) -> slots.incrementAndGet());
            return child;
        }
        OresFuture<Void> seal() { scope.seal(); return scope.getDone(); }
        public void close() { scope.close(); }
    }

    /** Caller drives one bounded round per turn on the parent task. A false
     * poll means pending. True or a thrown failure certifies branch retirement.
     * Cancellation is delivered by poll, including on subsequent cleanup turns.
     */
    interface Branch<T> {
        boolean poll(boolean cancel) throws Exception;
        // After normal retirement, transfer an ordinary Err only for try_join.
        // The ordinary join path keeps the Result intact for take().
        default Exception takeErrorIfPresent() { return null; }
        // Both operations are nonthrowing. A cancelled or faulted poll must
        // itself dispose of any captures before certifying retirement.
        void discard();
        T take();
    }
    record Pair<A,B>(A first, B second) {}
    static final class Join<A,B> {
        private final Branch<A> a;
        private final Branch<B> b;
        private final boolean failFast;
        private boolean leftDone, rightDone, reverse, consumed, cancelling;
        private Exception failure;
        Join(Branch<A> a, Branch<B> b, boolean failFast) {
            this.a = Objects.requireNonNull(a);
            this.b = Objects.requireNonNull(b);
            if (a == b) throw new IllegalArgumentException("duplicate branch");
            this.failFast = failFast;
        }
        private boolean leftValue, rightValue;
        private boolean advance(Branch<?> branch) {
            try {
                if (!branch.poll(cancelling)) return false;
                if (!cancelling) {
                    Exception error = failFast ? branch.takeErrorIfPresent() : null;
                    if (error != null) {
                        failure = error;
                        cancelling = true;
                    } else if (branch == a) leftValue = true;
                    else rightValue = true;
                }
            } catch (Exception e) {
                // Escaping faults stop either form, including ordinary join.
                if (failure != null && failure != e) e.addSuppressed(failure);
                failure = e;
                cancelling = true;
            }
            return true;
        }
        boolean poll(boolean cancel) {
            if (consumed) throw new IllegalStateException("consumed");
            if (leftDone && rightDone) return true;
            cancelling |= cancel;
            if (reverse && !rightDone) rightDone = advance(b);
            if (!leftDone) leftDone = advance(a);
            if (!reverse && !rightDone) rightDone = advance(b);
            if (cancelling) {
                if (leftValue) { leftValue = false; a.discard(); }
                if (rightValue) { rightValue = false; b.discard(); }
            }
            reverse = !reverse;
            return leftDone && rightDone;
        }
        Pair<A,B> take() throws Exception {
            if (consumed || !leftDone || !rightDone) throw new IllegalStateException();
            consumed = true;
            if (failure != null) throw failure;
            if (cancelling) throw new java.util.concurrent.CancellationException();
            return new Pair<>(a.take(), b.take());
        }
    }
}
