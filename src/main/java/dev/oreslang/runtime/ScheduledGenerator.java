package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

/** One producer continuation, one outstanding pull, and a physical close receipt. */
final class ScheduledGenerator<T> implements GeneratorRuntime.ScheduledEmitter<T> {
    private final Object lock = new Object();
    private Function<GeneratorRuntime.ScheduledEmitter<T>, TaskHandle<?>> launch;
    private TaskHandle<?> producer;
    private boolean closing;
    private boolean retired;
    private Throwable terminalFailure;
    private Throwable cleanupFailure;
    private OresFuture<GeneratorRuntime.Step<T>> pull;
    private OresFuture<Void> demand;
    private final OresFuture<Void> closed = new OresFuture<>(() -> false, () -> { });

    ScheduledGenerator(Function<GeneratorRuntime.ScheduledEmitter<T>, TaskHandle<?>> launch) {
        this.launch = Objects.requireNonNull(launch);
    }

    OresFuture<GeneratorRuntime.Step<T>> nextStep() {
        final Function<GeneratorRuntime.ScheduledEmitter<T>, TaskHandle<?>> starter;
        final OresFuture<Void> resume;
        final OresFuture<GeneratorRuntime.Step<T>> result;
        synchronized (lock) {
            if (retired) {
                return !closing && terminalFailure != null
                        ? OresFuture.failed(terminalFailure)
                        : OresFuture.completed(GeneratorRuntime.Step.doneStep());
            }
            if (closing || (pull != null && pull.isCancelled())) {
                return OresFuture.failed(new IllegalStateException("async generator is closing"));
            }
            if (pull != null && !pull.isDone()) {
                return OresFuture.failed(new IllegalStateException(
                        "concurrent AsyncIterator.next() is not permitted; await the outstanding pull first"));
            }
            starter = launch;
            launch = null;
            resume = demand;
            demand = null;
            result = new OresFuture<>(this::closeAsync);
            pull = result;
        }
        if (starter != null) start(starter);
        else if (resume != null) resume.completeFromRuntime(null);
        else throw new IllegalStateException("source generator lost its demand continuation");
        return result;
    }

    private void start(Function<GeneratorRuntime.ScheduledEmitter<T>, TaskHandle<?>> starter) {
        final TaskHandle<?> handle;
        try {
            handle = Objects.requireNonNull(starter.apply(this));
        } catch (RuntimeException | Error failure) {
            retire(failure, false);
            return;
        }
        final boolean cancel;
        synchronized (lock) {
            producer = handle;
            cancel = closing;
        }
        handle.getDone().whenCompleteRuntime((outcome, failure) -> {
            Throwable error = failure;
            if (outcome instanceof TaskHandle.Failed<?> failed) error = failed.failure();
            else if (outcome instanceof TaskHandle.Cancelled<?> cancelled) {
                // Runtime shutdown and actor STOP still settle an outstanding pull.
                error = new CancellationException(cancelled.reason());
            }
            retire(error, outcome instanceof TaskHandle.Cancelled<?>);
        });
        if (cancel) handle.cancel("async generator closed");
    }

    @Override
    public OresFuture<Void> yield(T value) {
        final OresFuture<GeneratorRuntime.Step<T>> result;
        final OresFuture<Void> resume;
        synchronized (lock) {
            if (closing || (pull != null && pull.isCancelled())) {
                // The tracked cancellation turn owns cleanup even if close won during this turn.
                return new OresFuture<>(() -> false, () -> { });
            }
            if (retired || pull == null || pull.isDone() || demand != null) {
                throw new IllegalStateException("source generator yielded without an outstanding pull");
            }
            result = pull;
            // Only nextStep owns demand. A successful result can be observed
            // immediately, so install the continuation before publishing it.
            resume = new OresFuture<>(() -> false, () -> { });
            demand = resume;
        }
        result.completeFromRuntime(GeneratorRuntime.Step.yielded(value));
        return resume;
    }

    @Override
    public void cleanupFailed(Throwable failure) {
        synchronized (lock) {
            if (cleanupFailure == null) cleanupFailure = failure;
        }
    }

    OresFuture<Void> closeAsync() {
        final TaskHandle<?> handle;
        final boolean neverStarted;
        synchronized (lock) {
            if (closing) return closed;
            closing = true;
            if (retired) {
                terminalFailure = null;
                return closed;
            }
            neverStarted = launch != null;
            launch = null;
            handle = producer;
        }
        if (neverStarted) retire(null, false);
        else if (handle != null) handle.cancel("async generator closed");
        return closed;
    }

    private void retire(Throwable failure, boolean taskCancelled) {
        final OresFuture<GeneratorRuntime.Step<T>> pending;
        final boolean wasClosing;
        final Throwable error;
        synchronized (lock) {
            if (retired) return;
            retired = true;
            wasClosing = closing;
            pending = pull;
            pull = null;
            demand = null;
            producer = null;
            // After physical unwind, a close-triggered cancellation is
            // successful only if all source cleanup completed successfully.
            error = taskCancelled && (wasClosing || cleanupFailure != null)
                    ? cleanupFailure : failure;
            terminalFailure = wasClosing ? null : error;
            cleanupFailure = null;
        }
        if (wasClosing && error != null) closed.failFromRuntime(error);
        else closed.completeFromRuntime(null);
        if (pending != null) {
            if (error == null) pending.completeFromRuntime(GeneratorRuntime.Step.doneStep());
            else pending.failFromRuntime(error);
        }
    }
}
