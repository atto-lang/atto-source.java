package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;

/**
 * Explicit host/runtime lifetime owner for scheduled Tasks.
 *
 * <p>Closing the scope requests cancellation and does not itself join
 * running children. Cancellation hooks and Future subscribers may execute
 * synchronously, so a bounded nonparking cancellation latency is NOT promised.
 * {@link #getDone()} is an observation-only Future and
 * settles only after the scope is sealed and every admitted TaskHandle has
 * reported physical scheduler quiescence. This class does not expose guest
 * actor/tenant cancellation rights or a source-language TaskScope type.</p>
 */
public final class TaskScope implements AutoCloseable {
    /** Distinguish the scope seal fence from downstream executor rejection. */
    static final class SealedAdmissionException extends RejectedExecutionException {
        SealedAdmissionException() { super("TaskScope is sealed"); }
    }

    private final OresScheduler scheduler;
    private final TaskCancellation cancellation = new TaskCancellation();
    private final Object admissionLock = new Object();
    private final OresFuture<Void> done = new OresFuture<>(() -> false, () -> { });
    private final OresFuture<List<Throwable>> cleanupFailures =
            new OresFuture<>(() -> false, () -> { });
    private final ArrayList<Throwable> releaseErrors = new ArrayList<>();
    private boolean sealed;
    private int active;
    // Observation retained through physical scope quiescence so source-level
    // structured concurrency can surface an unawaited child failure without
    // changing getDone() from a pure quiescence witness.
    private TaskHandle.TaskOutcome<?> firstNonSuccess;
    /** Fail-fast: the first failed child cancels its siblings (Kotlin/Loom). */
    private volatile boolean cancelSiblingsOnFailure;

    /**
     * Failed children whose result nobody had taken yet, kept only for the
     * hidden scope of a function body. Guarded by {@link #admissionLock}.
     */
    private ArrayList<UntakenFailure> untakenFailures;
    private int untakenLimit = 16;

    private record UntakenFailure(TaskHandle<?> child, TaskHandle.Failed<?> outcome) { }

    /**
     * For the scope of a function body: whoever takes a child's result gets its
     * failure too, so the scope reports only failures that nobody took.
     */
    public void reportOnlyUntakenFailures() {
        synchronized (admissionLock) {
            if (active != 0 || firstNonSuccess != null) {
                throw new IllegalStateException("the scope already has children");
            }
            untakenFailures = new ArrayList<>();
        }
    }

    /** The first failure that the scope itself has to report, or null. Ask after {@link #getDone()}. */
    public Throwable untakenFailure() {
        synchronized (admissionLock) {
            dropTakenFailures();
            return untakenFailures.isEmpty() ? null : untakenFailures.getFirst().outcome().failure();
        }
    }

    private void dropTakenFailures() {
        untakenFailures.removeIf(entry -> entry.child().result().sourceResultTaken()
                && !mustEscape(entry.outcome().failure()));
    }

    /** A panic or a failed cleanup is never absorbed by whoever takes the result. */
    public static boolean mustEscape(Throwable failure) {
        return failure instanceof UntrappableTaskFailure
                || failure instanceof TaskOwnedLeases.CleanupFailure
                || failure instanceof OresScheduler.CleanupIncompleteError;
    }

    /** A fail-fast scope has seen a child fail. Set before {@link #onFailure} runs. */
    private volatile boolean failed;
    private volatile Runnable onFailure;

    /** True once a child of a fail-fast scope has failed. */
    public boolean hasFailed() {
        return failed;
    }

    /**
     * True if {@code failure} only follows from a child's failure: the scope
     * refused a new child, or a sibling was cancelled.
     */
    public boolean followsFromFailure(Throwable failure) {
        Throwable cause = OresFuture.unwrap(failure);
        return failed && (cause instanceof SealedAdmissionException
                || cause instanceof java.util.concurrent.CancellationException
                || OresScheduler.isTaskCancelled(cause));
    }

    /** Runs {@code action} when a child of a fail-fast scope fails, on the child's thread. */
    public void onFailure(Runnable action) {
        onFailure = Objects.requireNonNull(action, "action");
    }

    /** Source task scopes are fail-fast unless declared {@code supervise}. */
    public void cancelSiblingsOnFailure(boolean enabled) {
        cancelSiblingsOnFailure = enabled;
    }

    TaskScope(OresScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Children run on the scheduler that made the scope, which for an actor is its own. */
    boolean runsOn(OresScheduler candidate) {
        return scheduler == candidate;
    }

    /** Atomically reserve a child slot or reject a sealed scope. */
    public <T> TaskHandle<T> startTask(OresScheduler.Task<T> task) {
        return startTask(task, () -> { });
    }

    /**
     * Runtime-only child admission with an exact physical-quiescence callback.
     * The callback runs after TaskHandle.getDone() settles and before this
     * scope retires the child's active slot. A callback failure is retained as
     * a structured child failure and cannot make the scope appear successful.
     */
    <T> TaskHandle<T> startTask(
            OresScheduler.Task<T> task,
            Runnable onPhysicalQuiescence) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(onPhysicalQuiescence, "onPhysicalQuiescence");
        synchronized (admissionLock) {
            if (sealed) {
                throw new SealedAdmissionException();
            }
            // Reservation linearizes against seal/cancel. Keep the monitor
            // free of scheduler dispatch: runtime-owned schedulers may run a
            // complete guest turn synchronously during TaskHandle.start().
            // Never wrap the signed join-slot counter: a negative count
            // could break the quiescence witness and scope accounting.
            if (active == Integer.MAX_VALUE) {
                throw new RejectedExecutionException("TaskScope child count exhausted");
            }
            active++;
        }
        final TaskHandle<T> child;
        try {
            child = TaskHandle.start(scheduler, task, cancellation);
        } catch (RuntimeException | Error admissionFailure) {
            // The reservation is already visible to concurrent seal/cancel;
            // undo it under the same lock, then publish completion outside.
            final boolean publish;
            synchronized (admissionLock) {
                active--;
                publish = sealed && active == 0;
            }
            if (publish) publishCompletion();
            throw admissionFailure;
        }
        // The child may have finished before callback registration. In that
        // case, OresFuture invokes subscribers synchronously; never deliver
        // arbitrary scope completion observers while holding admissionLock.
        // Any seal/cancel racing this interval sees active > 0 and waits for
        // childDone() after its actual scheduler quiescence.
        child.getDone().whenCompleteRuntime(
                (outcome, failure) -> {
                    Throwable completionFailure = failure;
                    try {
                        onPhysicalQuiescence.run();
                    } catch (RuntimeException | Error retirementFailure) {
                        if (completionFailure == null) {
                            completionFailure = retirementFailure;
                        } else if (completionFailure != retirementFailure) {
                            completionFailure.addSuppressed(retirementFailure);
                        }
                    }
                    List<Throwable> failedReleases;
                    try {
                        failedReleases = child.cleanupFailures().join();
                    } catch (RuntimeException cleanupObservationFailure) {
                        failedReleases = List.of(cleanupObservationFailure);
                    }
                    childDone(child, outcome, completionFailure, failedReleases);
                });
        return child;
    }

    private void childDone(
            TaskHandle<?> child,
            TaskHandle.TaskOutcome<?> outcome,
            Throwable observationFailure,
            List<Throwable> failedReleases) {
        boolean publish;
        synchronized (admissionLock) {
            if (active <= 0) {
                throw new IllegalStateException("TaskScope child accounting underflow");
            }
            // A post-quiescence callback is part of the compiler/runtime
            // ownership retirement chain. If it fails, the child did exit,
            // but the scope has NOT proved that its resources/loans were
            // reclaimed safely. Retain the exact failure and fail getDone()
            // closed; firstNonSuccessOutcome() alone is only diagnostic.
            if (observationFailure != null) {
                releaseErrors.add(observationFailure);
            }
            releaseErrors.addAll(failedReleases);
            // A failure outranks an earlier cancellation: a deliberately
            // cancelled child must never hide a sibling's real failure.
            if (firstNonSuccess == null
                    || (firstNonSuccess instanceof TaskHandle.Cancelled<?>
                            && (observationFailure != null
                                    || outcome instanceof TaskHandle.Failed<?>))) {
                if (observationFailure != null) {
                    firstNonSuccess =
                            new TaskHandle.Failed<>(observationFailure);
                } else if (outcome != null
                        && !(outcome instanceof TaskHandle.Success<?>)) {
                    firstNonSuccess = outcome;
                }
            }
            if (untakenFailures != null
                    && (observationFailure != null || outcome instanceof TaskHandle.Failed<?>)) {
                // A long loop of failing tasks must not pile up here.
                if (untakenFailures.size() >= untakenLimit) {
                    dropTakenFailures();
                    untakenLimit = Math.max(16, 2 * untakenFailures.size());
                }
                untakenFailures.add(new UntakenFailure(child, observationFailure != null
                        ? new TaskHandle.Failed<>(observationFailure) : (TaskHandle.Failed<?>) outcome));
            }
            active--;
            publish = sealed && active == 0;
        }
        // Outside the lock: cancellation hooks may re-enter scope bookkeeping.
        if (cancelSiblingsOnFailure
                && (observationFailure != null || outcome instanceof TaskHandle.Failed<?>)) {
            failed = true;
            // First the body, so that it is not resumed by the cancellation of
            // a sibling it waits for.
            Runnable action = onFailure;
            if (action != null) action.run();
            cancel("sibling task failed");
        }
        // Never deliver arbitrary Future subscribers under the admission lock.
        if (publish) publishCompletion();
    }

    private void publishCompletion() {
        final List<Throwable> snapshot;
        synchronized (admissionLock) {
            if (!sealed || active != 0) return;
            snapshot = List.copyOf(releaseErrors);
        }
        cleanupFailures.completeFromRuntime(snapshot);
        if (snapshot.isEmpty()) done.completeFromRuntime(null);
        else done.failFromRuntime(new TaskOwnedLeases.CleanupFailure(snapshot));
    }

    /** Stop admitting new children but let existing children complete normally. */
    public void seal() {
        boolean publish;
        synchronized (admissionLock) {
            sealed = true;
            publish = active == 0;
        }
        if (publish) publishCompletion();
    }

    /** Cancel owned children and seal admission. Does not wait for execution. */
    public boolean cancel(String reason) {
        Objects.requireNonNull(reason, "reason");
        if (reason.isBlank() || reason.length() > 256) {
            throw new IllegalArgumentException("reason must contain 1..256 nonblank characters");
        }
        synchronized (admissionLock) {
            sealed = true;
        }
        try {
            return cancellation.cancel(reason);
        } finally {
            boolean publish;
            synchronized (admissionLock) {
                publish = active == 0;
            }
            if (publish) publishCompletion();
        }
    }

    /**
     * The code that owns the scope was cancelled: cancel the children it has now. The scope
     * stays open, because the cleanup of that code may start tasks and wait for them.
     */
    public void cancelChildren() {
        cancellation.cancelChildren("owning task cancelled");
    }

    public boolean isCancellationRequested() {
        return cancellation.isCancelled();
    }

    /** Runtime diagnostics: completed child tokens must not be retained. */
    int liveCancellationChildren() {
        return cancellation.ownedChildCount();
    }

    /**
     * True quiescence witness for the currently admitted children, once the
     * scope is sealed. Callers should await it rather than blocking carriers.
     */
    public OresFuture<Void> getDone() {
        return done;
    }

    /** Child lease and compiler-owned quiescence-hook failures, fixed before scope retirement. */
    public OresFuture<List<Throwable>> cleanupFailures() {
        return cleanupFailures;
    }

    /**
     * First failed/cancelled child observed by this scope, if any.
     *
     * <p>Callers using this for source structured-concurrency semantics should
     * inspect it only after {@link #getDone()} has settled. It carries no
     * cancellation or retirement authority.</p>
     */
    public TaskHandle.TaskOutcome<?> firstNonSuccessOutcome() {
        synchronized (admissionLock) {
            return firstNonSuccess;
        }
    }

    /** Requests cancellation without joining; notification hooks may still take time. */
    @Override
    public void close() {
        cancel("scope closed");
    }
}
