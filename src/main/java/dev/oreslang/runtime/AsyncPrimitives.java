package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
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
        private record State<T>(Object token, Object owner, T value,
                                List<OresFuture<T>> waiters, boolean closed) {}
        private final AtomicReference<State<T>> state = new AtomicReference<>(
                new State<>(null, null, null, List.of(), false));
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
            for (;;) {
                State<T> s = state.get();
                if (s.closed) throw new IllegalStateException("retired");
                if (s.value != null) return new Claim<>(null, OresFuture.completed(s.value));
                if (s.owner == task) throw new IllegalStateException("recursive initialization");
                if (s.token == null) {
                    Object token = new Object();
                    if (state.compareAndSet(s, new State<>(token, task, null, List.of(), false)))
                        return new Claim<>(token, null);
                    continue;
                }
                if (s.waiters.size() >= limit) throw new RejectedExecutionException("waiter quota");
                AtomicReference<OresFuture<T>> ref = new AtomicReference<>();
                OresFuture<T> waiter = new OresFuture<>(() -> remove(ref.get()));
                ref.set(waiter);
                ArrayList<OresFuture<T>> next = new ArrayList<>(s.waiters);
                next.add(waiter);
                if (state.compareAndSet(s, new State<>(s.token, s.owner, null, List.copyOf(next), false)))
                    return new Claim<>(null, waiter);
            }
        }
        private void remove(OresFuture<T> waiter) {
            for (;;) {
                State<T> s = state.get();
                ArrayList<OresFuture<T>> next = new ArrayList<>(s.waiters);
                if (!next.remove(waiter)) return;
                if (state.compareAndSet(s, new State<>(s.token, s.owner, null, List.copyOf(next), false))) return;
            }
        }
        // Trusted scheduler calls only after physical retirement. Failure permits retry.
        boolean retired(Object token, T value, Throwable failure) {
            Objects.requireNonNull(token);
            if ((value == null) == (failure == null)) throw new IllegalArgumentException();
            for (;;) {
                State<T> s = state.get();
                if (s.token != token) return false;
                if (!state.compareAndSet(s, new State<>(null, null, value, List.of(), false))) continue;
                for (OresFuture<T> w : s.waiters) {
                    if (failure == null) w.completeFromRuntime(value);
                    else w.failFromRuntime(failure);
                }
                return true;
            }
        }
        void invalidate() {
            State<T> old = state.getAndSet(new State<>(null, null, null, List.of(), true));
            for (OresFuture<T> w : old.waiters) w.cancel(false);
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
        private final AtomicInteger slots;
        TaskGroup(OresScheduler scheduler, int limit) {
            if (limit < 1 || limit > 65536) throw new IllegalArgumentException();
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
        private boolean advance(Branch<?> branch) {
            try { return branch.poll(cancelling); }
            catch (Exception e) {
                if (failure == null) failure = e;
                if (failFast) cancelling = true;
                return true;
            }
        }
        boolean poll(boolean cancel) {
            if (consumed) throw new IllegalStateException("consumed");
            if (leftDone && rightDone) return true;
            cancelling |= cancel;
            if (reverse && !rightDone) rightDone = advance(b);
            if (!leftDone) leftDone = advance(a);
            if (!reverse && !rightDone) rightDone = advance(b);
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
