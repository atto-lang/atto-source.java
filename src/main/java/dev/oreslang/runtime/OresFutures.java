package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Structured combinators for language-level Future<T> values.
 *
 * <p>The public language primitive is {@link OresFuture}. CompletionStage is
 * accepted only as a host-interop input and is immediately normalized into an
 * OresFuture so dependent Oreslang work never inherits a host callback
 * execution policy.</p>
 *
 * <p>These combinators observe already-started Futures. Cancellation of
 * an aggregate detaches its waiters, NEVER cancelling its borrowed input
 * sources; only explicit owners such as TaskScope may revoke work.</p>
 */
public final class OresFutures {
    // Bound listener and input allocations for both guest and host adapters.
    // Keep parity with FutureCombinators; a source TaskScope can impose a
    // tighter actor/tenant-specific budget before invoking this helper.
    public static final int MAX_FAN_IN = 65_536;

    private OresFutures() { }

    public record Settled<T>(T value, Throwable error) {
        public boolean ok() {
            return error == null;
        }
    }

    public static <T> OresFuture<List<T>> all(List<?> awaitables) {
        List<OresFuture<T>> children = normalize(awaitables, "Futures.all");
        AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters =
                new AtomicReferenceArray<>(children.size());
        Runnable detachWaiters = () -> detachAll(waiters);

        OresFuture<List<T>> result = new OresFuture<>(() -> {
            // An aggregate only OBSERVES borrowed input Futures. Revoking
            // the observer must never cancel a shared Task or actor reply.
            // Structured child cancellation belongs to an owning TaskScope.
            detachWaiters.run();
        });
        if (children.isEmpty()) {
            result.completeFromRuntime(List.of());
            return result;
        }

        AtomicReferenceArray<Object> values = new AtomicReferenceArray<>(children.size());
        AtomicInteger remaining = new AtomicInteger(children.size());

        for (int index = 0; index < children.size(); index++) {
            if (result.isDone()) break;
            int slot = index;
            OresFuture.RuntimeWaiterRegistration registration =
                    children.get(index).whenCompleteRuntimeCancellable((value, failure) -> {
                        if (result.isDone()) {
                            detachWaiters.run();
                            return;
                        }
                        if (failure != null) {
                            if (children.get(slot).isCancelled()) {
                                result.cancel(false);
                            } else {
                                result.failFromRuntime(OresFuture.unwrap(failure));
                            }
                            detachWaiters.run();
                            return;
                        }
                        values.set(slot, value);
                        if (remaining.decrementAndGet() == 0) {
                            ArrayList<T> ordered = new ArrayList<>(children.size());
                            for (int i = 0; i < children.size(); i++) {
                                @SuppressWarnings("unchecked")
                                T item = (T) values.get(i);
                                ordered.add(item);
                            }
                            // Void futures complete with null; preserve their
                            // slots while keeping the aggregate immutable.
                            result.completeFromRuntime(Collections.unmodifiableList(ordered));
                            detachWaiters.run();
                        }
                    });
            waiters.set(slot, registration);
            if (result.isDone()) {
                OresFuture.RuntimeWaiterRegistration raced =
                        waiters.getAndSet(slot, null);
                if (raced != null) raced.detach();
            }
        }
        return result;
    }

    public static <T> OresFuture<T> race(List<?> awaitables) {
        List<OresFuture<T>> children = normalize(awaitables, "Futures.race");
        if (children.isEmpty()) {
            return OresFuture.failed(
                    new IllegalArgumentException("Futures.race requires at least one future"));
        }

        AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters =
                new AtomicReferenceArray<>(children.size());
        Runnable detachWaiters = () -> detachAll(waiters);

        OresFuture<T> result = new OresFuture<>(() -> {
            // An aggregate only OBSERVES borrowed input Futures. Revoking
            // the observer must never cancel a shared Task or actor reply.
            // Structured child cancellation belongs to an owning TaskScope.
            detachWaiters.run();
        });

        for (int index = 0; index < children.size(); index++) {
            if (result.isDone()) break;
            int slot = index;
            OresFuture<T> child = children.get(index);
            OresFuture.RuntimeWaiterRegistration registration =
                    child.whenCompleteRuntimeCancellable((value, failure) -> {
                        if (result.isDone()) {
                            detachWaiters.run();
                            return;
                        }

                        if (failure == null) {
                            result.completeFromRuntime(value);
                        } else if (child.isCancelled()) {
                            result.cancel(false);
                        } else {
                            result.failFromRuntime(OresFuture.unwrap(failure));
                        }
                        detachWaiters.run();
                    });
            waiters.set(slot, registration);
            if (result.isDone()) {
                OresFuture.RuntimeWaiterRegistration raced =
                        waiters.getAndSet(slot, null);
                if (raced != null) raced.detach();
            }
        }
        return result;
    }

    public static <T> OresFuture<List<Settled<T>>> allSettled(List<?> awaitables) {
        List<OresFuture<T>> children = normalize(awaitables, "Futures.all_settled");
        AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters =
                new AtomicReferenceArray<>(children.size());
        Runnable detachWaiters = () -> detachAll(waiters);
        OresFuture<List<Settled<T>>> result = new OresFuture<>(() -> {
            // An aggregate only OBSERVES borrowed input Futures. Revoking
            // the observer must never cancel a shared Task or actor reply.
            // Structured child cancellation belongs to an owning TaskScope.
            detachWaiters.run();
        });
        if (children.isEmpty()) {
            result.completeFromRuntime(List.of());
            return result;
        }

        AtomicReferenceArray<Settled<T>> settled =
                new AtomicReferenceArray<>(children.size());
        AtomicInteger remaining = new AtomicInteger(children.size());

        for (int index = 0; index < children.size(); index++) {
            if (result.isDone()) break;
            int slot = index;
            OresFuture.RuntimeWaiterRegistration registration =
                    children.get(index).whenCompleteRuntimeCancellable((value, failure) -> {
                            if (result.isDone()) {
                                detachWaiters.run();
                                return;
                            }
                            settled.set(
                                    slot,
                                    new Settled<>(
                                            failure == null ? value : null,
                                            failure == null ? null : OresFuture.unwrap(failure)));
                            if (remaining.decrementAndGet() == 0) {
                                ArrayList<Settled<T>> ordered =
                                        new ArrayList<>(children.size());
                                for (int i = 0; i < children.size(); i++) {
                                    ordered.add(settled.get(i));
                                }
                                result.completeFromRuntime(List.copyOf(ordered));
                                detachWaiters.run();
                            }
                        });
            waiters.set(slot, registration);
            if (result.isDone()) {
                OresFuture.RuntimeWaiterRegistration raced =
                        waiters.getAndSet(slot, null);
                if (raced != null) raced.detach();
            }
        }
        return result;
    }

    /**
     * Cancellation-aware replacement for the legacy Settled(value,error)
     * view. It preserves SUCCESS, FAILURE and runtime-authenticated CANCELLED
     * independently, including failures whose Throwable happens to be a
     * CancellationException. It does not cancel borrowed input sources.
     *
     * <p>Host-runtime staging only. The source compiler must enforce checked
     * throws/raises/panics before exposing this as a guest allSettled: an
     * Oreslang panic may never be reclassified as a catchable failure.</p>
     */
    public static <T> OresFuture<List<FutureCombinators.Outcome<T>>>
            allSettledDetailed(List<?> awaitables) {
        List<OresFuture<T>> children =
                normalize(awaitables, "Futures.all_settled_detailed");
        return FutureCombinators.allSettled(children);
    }

    /**
     * Guest all_settled: wait for every input and report each one, in input
     * order, through {@code view}. Unlike {@link #allSettledDetailed}, a
     * failure for which {@code escapes} returns true (panic, authority or
     * other untrappable failure) is NEVER converted to a settled value: it
     * fails the aggregate immediately, exactly as an un-trapped await would.
     *
     * <p>Only a runtime-authenticated cancelled input is reported as
     * CANCELLED; a CancellationException thrown as an ordinary value is not.
     * The view runs on the completing producer thread and must be pure,
     * allocation-bounded Java: it may not run guest code. Observation only:
     * borrowed inputs are never cancelled.</p>
     */
    public static <T, R> OresFuture<List<R>> settle(
            List<?> awaitables,
            java.util.function.Predicate<Throwable> escapes,
            java.util.function.Function<FutureCombinators.Outcome<T>, R> view) {
        Objects.requireNonNull(escapes, "escapes");
        Objects.requireNonNull(view, "view");
        List<OresFuture<T>> children = normalize(awaitables, "Future.all_settled");
        AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters =
                new AtomicReferenceArray<>(children.size());
        OresFuture<List<R>> result = new OresFuture<>(() -> detachAll(waiters));
        if (children.isEmpty()) {
            result.completeFromRuntime(List.of());
            return result;
        }
        AtomicReferenceArray<R> settled = new AtomicReferenceArray<>(children.size());
        AtomicInteger remaining = new AtomicInteger(children.size());
        for (int index = 0; index < children.size(); index++) {
            if (result.isDone()) break;
            int slot = index;
            OresFuture<T> child = children.get(index);
            OresFuture.RuntimeWaiterRegistration registration =
                    child.whenCompleteRuntimeCancellable((value, failure) -> {
                        if (result.isDone()) {
                            detachAll(waiters);
                            return;
                        }
                        FutureCombinators.Outcome<T> outcome;
                        if (failure == null) {
                            outcome = new FutureCombinators.Outcome<>(
                                    FutureCombinators.Status.SUCCESS, value, null);
                        } else {
                            Throwable cause = OresFuture.unwrap(failure);
                            if (child.isCancelled()) {
                                outcome = new FutureCombinators.Outcome<>(
                                        FutureCombinators.Status.CANCELLED, null, cause);
                            } else if (escapes.test(cause)) {
                                if (result.failFromRuntime(cause)) detachAll(waiters);
                                return;
                            } else {
                                outcome = new FutureCombinators.Outcome<>(
                                        FutureCombinators.Status.FAILURE, null, cause);
                            }
                        }
                        R item;
                        try {
                            item = view.apply(outcome);
                        } catch (RuntimeException | Error viewFailure) {
                            if (result.failFromRuntime(viewFailure)) detachAll(waiters);
                            return;
                        }
                        settled.set(slot, item);
                        if (remaining.decrementAndGet() == 0) {
                            ArrayList<R> ordered = new ArrayList<>(children.size());
                            for (int i = 0; i < children.size(); i++) ordered.add(settled.get(i));
                            result.completeFromRuntime(Collections.unmodifiableList(ordered));
                            detachAll(waiters);
                        }
                    });
            waiters.set(slot, registration);
            if (result.isDone()) {
                OresFuture.RuntimeWaiterRegistration raced = waiters.getAndSet(slot, null);
                if (raced != null) raced.detach();
            }
        }
        return result;
    }

    /**
     * Guest any: the first SUCCESS wins (input-order tie-break for inputs that
     * are already settled). Ordinary failures and authenticated cancellations
     * are skipped; an escaping failure (panic, authority) fails the aggregate
     * immediately rather than being hidden behind a later success. If every
     * input is cancelled the aggregate is cancelled; otherwise when every input
     * has failed it fails with {@link AllFailedException}. Empty input is
     * rejected. Observation only: losing inputs are never cancelled.
     */
    public static <T> OresFuture<T> firstSuccess(
            List<?> awaitables, java.util.function.Predicate<Throwable> escapes) {
        Objects.requireNonNull(escapes, "escapes");
        List<OresFuture<T>> children = normalize(awaitables, "Future.any");
        if (children.isEmpty()) {
            throw new IllegalArgumentException("Future.any requires at least one future");
        }
        int n = children.size();
        AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters =
                new AtomicReferenceArray<>(n);
        OresFuture<T> result = new OresFuture<>(() -> detachAll(waiters));
        AtomicInteger remaining = new AtomicInteger(n);
        AtomicInteger cancellations = new AtomicInteger();
        for (int index = 0; index < n; index++) {
            if (result.isDone()) break;
            int slot = index;
            OresFuture<T> child = children.get(index);
            OresFuture.RuntimeWaiterRegistration registration =
                    child.whenCompleteRuntimeCancellable((value, failure) -> {
                        if (result.isDone()) {
                            detachAll(waiters);
                            return;
                        }
                        if (failure == null) {
                            if (result.completeFromRuntime(value)) detachAll(waiters);
                            return;
                        }
                        Throwable cause = OresFuture.unwrap(failure);
                        if (child.isCancelled()) {
                            cancellations.incrementAndGet();
                        } else if (escapes.test(cause)) {
                            if (result.failFromRuntime(cause)) detachAll(waiters);
                            return;
                        }
                        if (remaining.decrementAndGet() != 0) return;
                        boolean won = cancellations.get() == n
                                ? result.cancel(false)
                                : result.failFromRuntime(new AllFailedException(
                                        n, n - cancellations.get(), cancellations.get()));
                        if (won) detachAll(waiters);
                    });
            waiters.set(slot, registration);
            if (result.isDone()) {
                OresFuture.RuntimeWaiterRegistration raced = waiters.getAndSet(slot, null);
                if (raced != null) raced.detach();
            }
        }
        return result;
    }

    /**
     * Every Future.any input finished without success. An ordinary, trappable
     * failure: it deliberately carries no cause chain, so a cancelled or host
     * cause cannot leak authority or make the aggregate untrappable.
     */
    public static final class AllFailedException extends RuntimeException {
        private final int inputs;
        private final int failures;
        private final int cancellations;

        AllFailedException(int inputs, int failures, int cancellations) {
            super("Future.any: none of " + inputs + " futures succeeded ("
                    + failures + " failed, " + cancellations + " cancelled)",
                    null, false, false);
            this.inputs = inputs;
            this.failures = failures;
            this.cancellations = cancellations;
        }

        public int inputs() { return inputs; }
        public int failures() { return failures; }
        public int cancellations() { return cancellations; }
    }

    private static void detachAll(
            AtomicReferenceArray<OresFuture.RuntimeWaiterRegistration> waiters) {
        for (int i = 0; i < waiters.length(); i++) {
            OresFuture.RuntimeWaiterRegistration registration =
                    waiters.getAndSet(i, null);
            if (registration != null) registration.detach();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> List<OresFuture<T>> normalize(
            List<?> awaitables,
            String operation) {
        Objects.requireNonNull(awaitables, "awaitables");
        if (awaitables.size() > MAX_FAN_IN) {
            throw new IllegalArgumentException(
                    operation + " exceeds maximum fan-in " + MAX_FAN_IN);
        }
        // Do not iterate a mutable, caller-owned List while installing
        // runtime waiters. Snapshot all arguments before any normalization
        // or host completion-stage subscription is created.
        List<?> snapshot = List.copyOf(awaitables);
        ArrayList<OresFuture<T>> children = new ArrayList<>(snapshot.size());
        for (Object awaitable : snapshot) {
            Objects.requireNonNull(awaitable, "future");
            if (awaitable instanceof OresFuture<?> ores) {
                children.add((OresFuture<T>) ores);
            } else if (awaitable instanceof CompletionStage<?> stage) {
                children.add(OresFuture.from((CompletionStage<? extends T>) stage));
            } else {
                throw new IllegalArgumentException(
                        operation + " expects every list element to be a Future");
            }
        }
        return List.copyOf(children);
    }
}
