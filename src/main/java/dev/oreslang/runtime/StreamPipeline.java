package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * One activation of a lazy Stream pipeline (atto-spec
 * language/iterator-stream-lazy-v1.md): map, filter, take, skip and flat_map
 * fused over a single upstream pull, plus the fold and collect terminals.
 *
 * <p>Demand-driven: no callback runs and nothing is read until a pull. A pull
 * is one cancellable scheduler task, so guest callbacks never run on a producer
 * thread, and at most one item is in transit. Each iterator starts with fresh
 * take/skip counters. A failure is sticky until close.</p>
 */
public final class StreamPipeline implements AsyncPull<Object> {
    /** Guest callback. Source tasks it starts are reported to {@code owned}. */
    @FunctionalInterface
    public interface Callback {
        Object call(Consumer<TaskHandle<Object>> owned, List<Object> arguments);
    }

    public sealed interface Stage permits Map, Filter, Take, Skip, FlatMap { }
    public record Map(Callback callback) implements Stage { }
    public record Filter(Callback callback) implements Stage { }
    public record Take(long count) implements Stage { }
    public record Skip(long count) implements Stage { }
    public record FlatMap(Callback callback) implements Stage { }

    private static final int MAX_STEPS_PER_TURN = 256;
    private static final Object YIELD_TURN = new Object();

    private final OresScheduler scheduler;
    /** Exactly one of these is the upstream. */
    private final AsyncPull<?> source;
    private final CombinedStreams combined;
    private final List<Stage> stages;
    private final long[] remaining;
    private final AsyncPull<?>[] inner;
    private final Object lock = new Object();
    private TaskHandle<Object> pull;
    private OresFuture<Void> closing;

    // Owned by the single active pull or terminal task.
    private final ArrayList<TaskHandle<Object>> owned = new ArrayList<>();
    private OresFuture<?> waiting;
    private int waitingFrom;
    private OresFuture<?> callbackResult;
    private OresFuture<Void> innerClosing;
    private boolean carrying;
    private Object value;
    private int at;
    private boolean finished;
    private Throwable failure;

    StreamPipeline(OresScheduler scheduler, AsyncPull<?> source, List<Stage> stages) {
        this(scheduler, Objects.requireNonNull(source, "source"), null, stages);
    }

    StreamPipeline(OresScheduler scheduler, CombinedStreams combined, List<Stage> stages) {
        this(scheduler, null, Objects.requireNonNull(combined, "combined"), stages);
    }

    private StreamPipeline(OresScheduler scheduler, AsyncPull<?> source,
            CombinedStreams combined, List<Stage> stages) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.source = source;
        this.combined = combined;
        this.stages = List.copyOf(stages);
        this.remaining = new long[stages.size()];
        this.inner = new AsyncPull<?>[stages.size()];
        for (int i = 0; i < remaining.length; i++) {
            if (stages.get(i) instanceof Take take) remaining[i] = take.count();
            else if (stages.get(i) instanceof Skip skip) remaining[i] = skip.count();
        }
    }

    /** A Step, a Future to wait for, or YIELD_TURN. Throws the sticky failure. */
    private Object poll() {
        for (int steps = 0; steps < MAX_STEPS_PER_TURN; steps++) {
            if (failure != null) throw sneaky(failure);
            try {
                if (innerClosing != null) {
                    if (!innerClosing.isDone()) return innerClosing;
                    OresFuture<Void> closed = innerClosing;
                    innerClosing = null;
                    closed.join();
                }
                if (carrying) {
                    Object moved = runStages();
                    if (moved != null) return moved;
                    continue;
                }
                if (finished) return GeneratorRuntime.Step.doneStep();
                if (waiting == null) {
                    int from = deepestInner();
                    if (exhaustedAfter(from)) {
                        finished = true;
                        continue;
                    }
                    waitingFrom = from;
                    if (from >= 0 || combined == null) waiting = (from < 0 ? source : inner[from]).nextStep();
                }
                GeneratorRuntime.Step<?> step;
                if (waiting == null) {
                    Object polled = combined.poll();
                    if (polled instanceof OresFuture<?>) return polled;
                    step = (GeneratorRuntime.Step<?>) polled;
                } else {
                    if (!waiting.isDone()) return waiting;
                    OresFuture<?> settled = waiting;
                    waiting = null;
                    step = (GeneratorRuntime.Step<?>) settled.join();
                }
                if (step.done()) {
                    if (waitingFrom < 0) {
                        finished = true;
                    } else {
                        innerClosing = inner[waitingFrom].closeAsync();
                        inner[waitingFrom] = null;
                    }
                    continue;
                }
                carrying = true;
                value = step.value();
                at = waitingFrom + 1;
            } catch (RuntimeException | Error failed) {
                failure = OresFuture.unwrap(failed);
                carrying = false;
                value = null;
            }
        }
        return YIELD_TURN;
    }

    private int deepestInner() {
        for (int i = inner.length - 1; i >= 0; i--) if (inner[i] != null) return i;
        return -1;
    }

    /** A spent take() after this position means another pull could yield nothing. */
    private boolean exhaustedAfter(int position) {
        for (int i = position + 1; i < stages.size(); i++) {
            if (stages.get(i) instanceof Take && remaining[i] == 0) return true;
        }
        return false;
    }

    /** Null when the item was consumed; a Step when it came out; else a wait. */
    private Object runStages() {
        while (at < stages.size()) {
            Stage stage = stages.get(at);
            switch (stage) {
                case Take ignored -> {
                    remaining[at]--;
                    at++;
                }
                case Skip ignored -> {
                    if (remaining[at] > 0) {
                        remaining[at]--;
                        return drop();
                    }
                    at++;
                }
                case Map map -> {
                    Object result = settle(map.callback(), List.of(value));
                    if (result == callbackResult && callbackResult != null) return result;
                    value = Objects.requireNonNull(result, "Stream.map callback produced void");
                    at++;
                }
                case Filter filter -> {
                    Object result = settle(filter.callback(), List.of(value));
                    if (result == callbackResult && callbackResult != null) return result;
                    if (!(result instanceof Boolean keep)) {
                        throw new IllegalArgumentException("Stream.filter predicate must return bool");
                    }
                    if (!keep) return drop();
                    at++;
                }
                case FlatMap flat -> {
                    Object result = settle(flat.callback(), List.of(value));
                    if (result == callbackResult && callbackResult != null) return result;
                    if (result instanceof ChannelStream<?> stream) inner[at] = stream.iterate(scheduler);
                    else if (result instanceof AsyncPull<?> iterator) inner[at] = iterator;
                    else throw new IllegalArgumentException(
                            "Stream.flat_map callback must return Stream<U> or AsyncIterator<U>");
                    return drop();
                }
            }
        }
        Object out = value;
        drop();
        return GeneratorRuntime.Step.yielded(out);
    }

    private Object drop() {
        carrying = false;
        value = null;
        return null;
    }

    /**
     * Run a callback once. A plain guest function can still be lowered to a
     * resumable task (recursion, cooperation); wait for it rather than calling
     * again. The checker has already rejected callbacks that return a Future.
     */
    private Object settle(Callback callback, List<Object> arguments) {
        if (callbackResult == null) {
            Object result = callback.call(owned::add, arguments);
            if (!(result instanceof OresFuture<?> pending)) return result;
            callbackResult = pending;
        }
        if (!callbackResult.isDone()) return callbackResult;
        OresFuture<?> settled = callbackResult;
        callbackResult = null;
        owned.removeIf(callee -> callee.getDone().isDone());
        return settled.join();
    }

    /** Revoke in-flight waits. An item that already arrived is kept. */
    private void interrupt() {
        for (TaskHandle<Object> callee : owned) callee.cancel("stream pull cancelled");
        if (waiting != null && !waiting.isDone()) {
            waiting.cancel(false);
            waiting = null;
        }
        if (combined != null) combined.interrupt();
    }

    private OresFuture<?> unretiredCallee() {
        for (TaskHandle<Object> callee : owned) {
            if (!callee.getDone().isDone()) return callee.getDone();
        }
        owned.clear();
        callbackResult = null;
        return null;
    }

    private abstract class PipelineTask implements OresScheduler.CleanupAwareTask<Object> {
        private boolean unwinding;

        @Override
        public final OresScheduler.Step<Object> resume(OresScheduler.Resume resume) {
            if (!unwinding && resume.failure() instanceof java.util.concurrent.CancellationException
                    && OresScheduler.cancellationCleanupTurn()) {
                unwinding = true;
                interrupt();
            }
            if (!unwinding) return advance();
            OresFuture<?> callee = unretiredCallee();
            if (callee != null) return OresScheduler.await(callee);
            return unwound();
        }

        abstract OresScheduler.Step<Object> advance();

        OresScheduler.Step<Object> unwound() {
            return OresScheduler.done(null);
        }
    }

    @Override
    public OresFuture<GeneratorRuntime.Step<Object>> nextStep() {
        return nextStep(ignored -> { });
    }

    /** As nextStep, also handing the pull task to an awaiting owner. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public OresFuture<GeneratorRuntime.Step<Object>> nextStep(Consumer<TaskHandle<Object>> owner) {
        TaskHandle<Object> started;
        try {
            started = pullTask(owner);
        } catch (IllegalStateException overlap) {
            return OresFuture.failed(overlap);
        }
        return started == null ? OresFuture.completed(GeneratorRuntime.Step.doneStep())
                : (OresFuture) started.result();
    }

    private TaskHandle<Object> pullTask(Consumer<TaskHandle<Object>> owner) {
        synchronized (lock) {
            if (closing != null) return null;
            // The result can settle just before the task retires. Only a pull
            // whose result is still open is a real overlap; the next task then
            // waits for retirement before touching pipeline state.
            if (pull != null && !pull.result().isDone()) {
                throw new IllegalStateException(
                        "E_CONCURRENT_PULL: AsyncIterator.next() is already outstanding; await it first");
            }
            TaskHandle<Object> previous = pull;
            pull = scheduler.startTracked(new PipelineTask() {
                @Override
                OresScheduler.Step<Object> advance() {
                    if (previous != null && !previous.getDone().isDone()) {
                        return OresScheduler.await(previous.getDone());
                    }
                    Object polled = poll();
                    if (polled == YIELD_TURN) return OresScheduler.cooperate();
                    if (polled instanceof OresFuture<?> wait) return OresScheduler.await(wait);
                    return OresScheduler.done(polled);
                }
            });
            owner.accept(pull);
            return pull;
        }
    }

    @Override
    public OresFuture<Void> closeAsync() {
        TaskHandle<Object> active;
        OresFuture<Void> receipt;
        synchronized (lock) {
            if (closing != null) return closing;
            receipt = closing = new OresFuture<>(() -> false, () -> { });
            active = pull;
        }
        if (active == null) {
            closeSources(receipt);
        } else {
            active.cancel("stream iterator closed");
            active.getDone().whenCompleteRuntime((ignored, failed) -> closeSources(receipt));
        }
        return receipt;
    }

    /** Close every open upstream; report the first cleanup failure. */
    private void closeSources(OresFuture<Void> receipt) {
        ArrayList<OresFuture<Void>> closes = new ArrayList<>();
        if (innerClosing != null) closes.add(innerClosing);
        for (int i = inner.length - 1; i >= 0; i--) {
            if (inner[i] != null) closes.add(inner[i].closeAsync());
        }
        if (combined == null) closes.add(source.closeAsync());
        else combined.closeInto(closes);
        OresFutures.<Void>allSettled(closes).whenCompleteRuntime((settled, failed) -> {
            Throwable first = failed;
            if (settled != null) {
                for (OresFutures.Settled<Void> one : settled) if (first == null) first = one.error();
            }
            if (first == null) receipt.completeFromRuntime(null);
            else receipt.failFromRuntime(first);
        });
    }

    private abstract class Terminal extends PipelineTask {
        private Object result;
        private Throwable failed;
        private boolean settling;

        /** Null to continue, or a wait. Call finish() to stop. */
        abstract Object accept(GeneratorRuntime.Step<?> step);

        final void finish(Object value) {
            result = value;
            settling = true;
        }

        @Override
        final OresScheduler.Step<Object> advance() {
            try {
                for (int steps = 0; !settling; steps++) {
                    if (steps == MAX_STEPS_PER_TURN) return OresScheduler.cooperate();
                    Object polled = pending() ? null : poll();
                    if (polled == YIELD_TURN) return OresScheduler.cooperate();
                    if (polled instanceof OresFuture<?> wait) return OresScheduler.await(wait);
                    Object wait = accept((GeneratorRuntime.Step<?>) polled);
                    if (wait != null) return OresScheduler.await((OresFuture<?>) wait);
                }
            } catch (RuntimeException | Error failure) {
                failed = OresFuture.unwrap(failure);
                settling = true;
            }
            return settleAfterClose(false);
        }

        boolean pending() {
            return false;
        }

        @Override
        final OresScheduler.Step<Object> unwound() {
            return settleAfterClose(true);
        }

        private OresScheduler.Step<Object> settleAfterClose(boolean cancelled) {
            OresFuture<Void> closed = closeAsync();
            if (!closed.isDone()) return OresScheduler.await(closed);
            if (cancelled) return OresScheduler.done(null);
            if (failed != null) throw sneaky(failed);
            closed.join();
            return OresScheduler.done(result);
        }
    }

    TaskHandle<Object> fold(Object initial, Callback callback) {
        return scheduler.startTracked(new Terminal() {
            private Object accumulator = initial;
            private Object item;

            @Override
            boolean pending() {
                return item != null;
            }

            @Override
            Object accept(GeneratorRuntime.Step<?> step) {
                if (item == null) {
                    if (step.done()) {
                        finish(accumulator);
                        return null;
                    }
                    item = step.value();
                }
                Object result = settle(callback, List.of(accumulator, item));
                if (result == callbackResult && callbackResult != null) return result;
                accumulator = Objects.requireNonNull(result, "Stream.fold callback produced void");
                item = null;
                return null;
            }
        });
    }

    TaskHandle<Object> collect(long maxItems, java.util.function.Function<List<Object>, Object> success,
            LongFunction<Object> overflow) {
        return scheduler.startTracked(new Terminal() {
            private final ArrayList<Object> items = new ArrayList<>();

            @Override
            Object accept(GeneratorRuntime.Step<?> step) {
                if (step.done()) finish(success.apply(items));
                else if (items.size() == maxItems) finish(overflow.apply(maxItems));
                else items.add(step.value());
                return null;
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> RuntimeException sneaky(Throwable failure) throws X {
        throw (X) failure;
    }
}
