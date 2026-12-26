package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Guest-facing bounded orchestration (std.async map_limit / parallel_limit)
 * over the structured {@link TaskMapParallel} host primitive.
 *
 * <p>Unlike Future.all/race/any, these operations OWN the work they start:
 * each item runs as a child Task in a private TaskScope, at most
 * {@code limit} children are physically active, and results keep input
 * order. On the first failure no further item is admitted and admitted
 * siblings are cancelled.</p>
 *
 * <p>The returned Future settles only after every admitted child has
 * physically retired (defers run, guards released), so code after
 * {@code await} never overlaps leftover work it started. Cancelling the
 * returned Future, or cancelling the tracked Task that started the
 * operation, cancels the whole operation.</p>
 */
public final class SourceOrchestration {
    /** Children may legitimately produce void/null; TaskMapParallel may not. */
    private static final Object NULL_SLOT = new Object() {
        @Override public String toString() { return "<void>"; }
    };

    private SourceOrchestration() { }

    /** Guest-adapter factory: build a LAZY child Task for one input item. */
    @FunctionalInterface
    public interface ChildFactory {
        OresScheduler.Task<Object> create(Object item);
    }

    public static OresFuture<Object> mapLimit(
            OresScheduler scheduler, List<?> items, long limit, ChildFactory factory) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(factory, "factory");
        if (limit < 1) {
            throw new IllegalArgumentException(
                    "Future.map_limit: limit must be at least 1, got " + limit);
        }
        // TaskMapParallel bounds both size and limit; clamp the limit to the
        // input size first so a large limit on a small input is not rejected.
        if (items.size() > 65_536) throw new IllegalArgumentException("map_limit input size exceeds 65536");
        int bounded = (int) Math.min(limit, Math.max(1, Math.min(items.size(), 65_536)));

        Function<Object, OresScheduler.Task<Object>> lazy = item -> {
            OresScheduler.Task<Object> child =
                    Objects.requireNonNull(factory.create(item), "map_limit child");
            // Preserve the cleanup-aware marker: such a child receives an
            // authenticated cancellation turn to retire what it owns.
            if (child instanceof OresScheduler.CleanupAwareTask<Object>) {
                return new OresScheduler.CleanupAwareTask<Object>() {
                    @Override
                    public OresScheduler.Step<Object> resume(OresScheduler.Resume resume)
                            throws Exception {
                        return nullSlot(child.resume(resume));
                    }
                };
            }
            return resume -> nullSlot(child.resume(resume));
        };

        TaskMapParallel.MapHandle<Object> handle =
                TaskMapParallel.mapLimit(scheduler, List.copyOf(items), bounded, lazy);

        AtomicReference<AutoCloseable> parentLink = new AtomicReference<>();
        AtomicBoolean published = new AtomicBoolean();
        OresFuture<Object> result = new OresFuture<>(
                () -> true, () -> handle.cancel("map_limit result cancelled"), () -> { }, true);

        Runnable publish = () -> {
            if (!handle.result().isDone() || !handle.getDone().isDone()) return;
            if (!published.compareAndSet(false, true)) return;
            closeQuietly(parentLink.getAndSet(null));
            OresFuture<List<Object>> outcome = handle.result();
            // Direct result cancellation records a request. Only this callback
            // may publish it, after both coordinator and children have retired.
            Throwable cleanup = null;
            try {
                handle.getDone().join();
            } catch (java.util.concurrent.CompletionException
                     | java.util.concurrent.CancellationException failure) {
                cleanup = OresFuture.unwrap(failure);
            }
            try {
                if (cleanup != null) {
                    result.failFromRuntime(cleanup);
                } else if (outcome.isCancelled()) {
                    result.cancel(false);
                } else {
                    List<Object> raw = outcome.join();
                    ArrayList<Object> ordered = new ArrayList<>(raw.size());
                    for (Object value : raw) ordered.add(value == NULL_SLOT ? null : value);
                    result.completeFromRuntime(Collections.unmodifiableList(ordered));
                }
            } catch (java.util.concurrent.CompletionException
                     | java.util.concurrent.CancellationException failure) {
                result.failFromRuntime(OresFuture.unwrap(failure));
            } finally {
                // A request racing normal publication wins only if it acquired
                // deferred admission before the terminal state transition.
                if (result.deferredCancellationCause() != null) {
                    if (cleanup == null) result.completeDeferredCancellationFromRuntime();
                    else result.failDeferredCleanupFromRuntime(cleanup);
                }
            }
        };
        handle.result().whenCompleteRuntime((value, failure) -> publish.run());
        handle.getDone().whenCompleteRuntime((value, failure) -> publish.run());

        // Structured: a cancelled parent Task cancels the work it started.
        AutoCloseable link = TaskHandle.onCurrentTaskCancellation(
                () -> handle.cancel("map_limit parent task cancelled"));
        parentLink.set(link);
        if (published.get()) closeQuietly(parentLink.getAndSet(null));
        return result;
    }

    private static OresScheduler.Step<Object> nullSlot(OresScheduler.Step<Object> step) {
        if (step instanceof OresScheduler.Done<Object> done && done.value() == null) {
            return OresScheduler.done(NULL_SLOT);
        }
        return step;
    }

    /**
     * Structured ownership for a runtime-started operation: cancelling the
     * tracked Task that is running now cancels {@code handle}. The link is
     * released once {@code handle} physically retires.
     */
    public static void cancelWithCurrentTask(TaskHandle<?> handle, String reason) {
        AutoCloseable link = TaskHandle.onCurrentTaskCancellation(() -> handle.cancel(reason));
        if (link != null) handle.getDone().whenCompleteRuntime((value, failure) -> closeQuietly(link));
    }

    /** Evaluator access to the package-private current-task cancellation hook. */
    public static AutoCloseable onCurrentTaskCancellation(Runnable hook) {
        return TaskHandle.onCurrentTaskCancellation(hook);
    }

    private static void closeQuietly(AutoCloseable link) {
        if (link == null) return;
        try {
            link.close();
        } catch (Exception ignored) {
            // Subscription.close() is declared without checked exceptions.
        }
    }
}
