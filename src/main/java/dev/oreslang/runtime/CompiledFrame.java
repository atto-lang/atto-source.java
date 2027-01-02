package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * One call of a compiled function that can wait. Its locals are fields, so a
 * waiting call needs no thread. {@link Driver} runs a whole stack of them as
 * one scheduler task.
 */
public abstract class CompiledFrame {
    private static final Object SUSPENDED = new Object();

    /** Where the next {@link #turn} goes on. */
    protected int pc;
    private CompiledFrame called;
    private TaskHandle<Object> child;
    private OresScheduler.Step<Object> step;

    /** Runs until the function returns its result or has to wait. {@code in} is the result of what it waited for. */
    protected abstract Object turn(Object in) throws Exception;

    /** What was waited for has failed, or this call is cancelled. Without a {@code try} around the wait, so does this call. */
    protected Object failed(Throwable failure) throws Exception { throw raise(failure); }

    /** Waits for the result of another compiled function. */
    protected final Object call(CompiledFrame frame) {
        called = Objects.requireNonNull(frame);
        return SUSPENDED;
    }

    protected final Object await(OresFuture<?> future) { return suspend(OresScheduler.await(future)); }

    /** Only a task started by this call is owned. Awaiting an existing
     * future must never cancel somebody else's work. */
    protected final Object awaitTask(TaskHandle<Object> task) {
        child = Objects.requireNonNull(task);
        return await(child.getDone());
    }

    protected final Object cooperate() { return suspend(OresScheduler.cooperate()); }

    protected final Object suspend(OresScheduler.Step<Object> next) {
        step = Objects.requireNonNull(next);
        return SUSPENDED;
    }

    /** A function that never waits. */
    public static CompiledFrame of(Callable<Object> body) {
        return new CompiledFrame() {
            @Override protected Object turn(Object in) throws Exception { return body.call(); }
        };
    }

    /** What goes on when {@code cleanup} fails in a {@code finally} that runs because of {@code pending}, if that is set. */
    protected static Throwable combined(Throwable pending, Throwable cleanup) {
        try { throw GuestFinally.failed(pending, cleanup); }
        catch (RuntimeException | Error failure) { return failure; }
    }

    protected static Exception raise(Throwable failure) {
        if (failure instanceof Error error) throw error;
        return failure instanceof Exception exception ? exception : new IllegalStateException(failure);
    }

    /** One task: a function that can wait, and everything that it calls and waits for. */
    static final class Driver implements OresScheduler.CleanupAwareTask<Object> {
        private final ArrayDeque<CompiledFrame> frames = new ArrayDeque<>();
        private final ActorRuntime runtime;
        private final int quota = LogicalStackQuota.heapCallQuota(), depth = LogicalStackQuota.chargeHeapCall();
        private final TaskContext context = TaskContext.current();
        private Throwable cancelled;
        private boolean drainingChild;

        Driver(ActorRuntime runtime, CompiledFrame first) {
            this.runtime = Objects.requireNonNull(runtime);
            frames.push(first);
        }

        @Override public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) throws Exception {
            boolean cleans = OresScheduler.cancellationCleanupTurn(), cancels = cleans && cancelled == null;
            if (cancels) cancelled = resume.failure();
            if (frames.isEmpty()) throw new IllegalStateException("a finished function was resumed");
            TaskContext previous = TaskContext.install(context);
            var turn = LogicalStackQuota.enterHeapTurn(depth, quota);
            try {
                return run(resume, cancels);
            } catch (Exception | Error failure) {
                frames.clear();
                // The scheduler reports the cancellation itself, once every `finally` has run.
                if (cleans && failure == cancelled) return OresScheduler.done(null);
                throw failure;
            } finally {
                LogicalStackQuota.exitHeapTurn(turn);
                TaskContext.install(previous);
            }
        }

        private OresScheduler.Step<Object> run(OresScheduler.Resume resume, boolean cancels) throws Exception {
            Object value = resume.value();
            Throwable failure = resume.failure() == null ? null : OresFuture.unwrap(resume.failure());
            CompiledFrame owner = frames.peek();
            if (owner.child != null) {
                if (cancels) {
                    // Cancellation interrupts the original wait. Rejoin the
                    // physical retirement barrier in a shielded cleanup turn.
                    owner.child.cancel("awaiting caller cancelled");
                    drainingChild = true;
                    return OresScheduler.await(owner.child.getDone());
                }
                owner.child = null;
                if (drainingChild) {
                    drainingChild = false;
                    cancels = true;
                } else if (failure == null) {
                    switch ((TaskHandle.TaskOutcome<?>) value) {
                        case TaskHandle.Success<?> success -> value = success.value();
                        case TaskHandle.Failed<?> failed -> failure = failed.failure();
                        case TaskHandle.Cancelled<?> ignored -> failure = OresScheduler.taskCancelled();
                    }
                }
            }
            // The cancellation of this task itself arrives in a cleanup turn, and only a `finally` sees it.
            if (cancels) failure = cancelled;
            if (!cancels && failure != null && failure.getClass() == java.util.concurrent.CancellationException.class)
                failure = OresScheduler.taskCancelled();
            while (true) {
                CompiledFrame frame = frames.peek();
                Object out;
                try {
                    out = failure == null ? frame.turn(value) : frame.failed(failure);
                    failure = null;
                } catch (Exception | Error thrown) {
                    frames.pop();
                    if (frames.isEmpty()) throw thrown;
                    failure = thrown;
                    continue;
                }
                value = null;
                if (out != SUSPENDED) {
                    frames.pop();
                    if (frames.isEmpty()) return OresScheduler.done(out);
                    // Every await ends a step of the actor, whether or not it paused (atto-spec S-67).
                    runtime.commitCurrentActorStep();
                    value = out;
                } else if (frame.called != null) {
                    runtime.commitCurrentActorStep();
                    CompiledFrame next = frame.called;
                    frame.called = null;
                    if (depth + frames.size() < quota) frames.push(next);
                    else failure = new LogicalStackOverflowException("calls that wait", depth + frames.size(), quota, false);
                } else {
                    OresScheduler.Step<Object> next = frame.step;
                    frame.step = null;
                    if (!(next instanceof OresScheduler.Cooperate<?>)) runtime.commitCurrentActorStep();
                    return next;
                }
            }
        }
    }
}
