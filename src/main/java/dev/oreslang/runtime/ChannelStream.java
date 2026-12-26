package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Guest {@code Stream<T>} over a borrowed channel ({@code Stream.from_ch}).
 *
 * <p>A demand-driven readable view, not a buffer: nothing is read until an
 * iterator is pulled, so channel backpressure reaches the producer unchanged.
 * One iterator at a time holds the exclusive read lease. Closing it cancels
 * its pending read, never the channel. Other direct readers of the channel
 * still compete for items; this is work sharing, not broadcast.</p>
 */
public final class ChannelStream<T> {
    private static final int MAX_STAGES = 256;
    private final ChannelRuntime.Channel<T> channel;
    /** Shared by every Stream derived from the same from_ch call. */
    private final AtomicReference<ChannelIterator<T>> lease;
    private final List<StreamPipeline.Stage> stages;

    public ChannelStream(ChannelRuntime.Channel<T> channel) {
        this(Objects.requireNonNull(channel, "channel"), new AtomicReference<>(), List.of());
    }

    private ChannelStream(ChannelRuntime.Channel<T> channel,
            AtomicReference<ChannelIterator<T>> lease, List<StreamPipeline.Stage> stages) {
        this.channel = channel;
        this.lease = lease;
        this.stages = stages;
    }

    /** A new lazy descriptor; reads nothing and runs no callback. */
    public ChannelStream<T> with(StreamPipeline.Stage stage) {
        if (stages.size() == MAX_STAGES) {
            throw new IllegalArgumentException("Stream pipeline exceeds " + MAX_STAGES + " stages");
        }
        ArrayList<StreamPipeline.Stage> next = new ArrayList<>(stages);
        next.add(Objects.requireNonNull(stage, "stage"));
        return new ChannelStream<>(channel, lease, List.copyOf(next));
    }

    public boolean hasStages() {
        return !stages.isEmpty();
    }

    /** Acquire the lease and start this Stream's pipeline over it. */
    public AsyncPull<?> iterate(OresScheduler scheduler) {
        ChannelIterator<T> source = asyncIter();
        return stages.isEmpty() ? source : new StreamPipeline(scheduler, source, stages);
    }

    public TaskHandle<Object> fold(OresScheduler scheduler, Object initial, StreamPipeline.Callback callback) {
        return new StreamPipeline(scheduler, asyncIter(), stages).fold(initial, callback);
    }

    public TaskHandle<Object> collect(OresScheduler scheduler, long maxItems,
            java.util.function.Function<List<Object>, Object> success,
            java.util.function.LongFunction<Object> overflow) {
        return new StreamPipeline(scheduler, asyncIter(), stages).collect(maxItems, success, overflow);
    }

    /** Acquire the exclusive read lease; it is released by closing the iterator. */
    private ChannelIterator<T> asyncIter() {
        ChannelIterator<T> iterator = new ChannelIterator<>(this);
        if (!lease.compareAndSet(null, iterator)) {
            throw new IllegalStateException(
                    "E_STREAM_LEASE: Stream already has an active iterator; close it before calling async_iter again");
        }
        return iterator;
    }

    public static final class ChannelIterator<T> implements AsyncPull<T> {
        private final ChannelStream<T> stream;
        private final AsyncSequences.Cursor<T> cursor;
        private final Object lock = new Object();
        private OresFuture<GeneratorRuntime.Step<T>> pending;
        private OresFuture<Void> closing;

        private ChannelIterator(ChannelStream<T> stream) {
            this.stream = stream;
            this.cursor = AsyncSequences.fromChannel(stream.channel);
        }

        @Override
        public OresFuture<GeneratorRuntime.Step<T>> nextStep() {
            AtomicReference<OresFuture<Optional<T>>> source = new AtomicReference<>();
            OresFuture<GeneratorRuntime.Step<T>> step = new OresFuture<>(() -> {
                OresFuture<Optional<T>> active = source.get();
                if (active != null) active.cancel(false);
            });
            synchronized (lock) {
                if (closing != null) return OresFuture.completed(GeneratorRuntime.Step.doneStep());
                if (pending != null && !pending.isDone()) {
                    return OresFuture.failed(new IllegalStateException(
                            "E_CONCURRENT_PULL: AsyncIterator.next() is already outstanding; await it first"));
                }
                pending = step;
            }
            OresFuture<Optional<T>> read = cursor.nextAsync();
            source.set(read);
            if (step.isCancelled()) read.cancel(false);
            read.whenCompleteRuntime((item, failure) -> {
                if (failure == null) {
                    step.completeFromRuntime(item.isPresent()
                            ? GeneratorRuntime.Step.yielded(item.get())
                            : GeneratorRuntime.Step.doneStep());
                } else if (read.isCancelled()) {
                    step.cancel(false);
                } else {
                    step.failFromRuntime(OresFuture.unwrap(failure));
                }
            });
            return step;
        }

        @Override
        public OresFuture<Void> closeAsync() {
            OresFuture<Void> receipt;
            OresFuture<GeneratorRuntime.Step<T>> outstanding;
            synchronized (lock) {
                if (closing != null) return closing;
                // Not cancellable: every caller shares this one receipt.
                receipt = closing = new OresFuture<>(() -> false, () -> { });
                outstanding = pending;
            }
            cursor.close();
            Runnable release = () -> {
                stream.lease.compareAndSet(this, null);
                receipt.completeFromRuntime(null);
            };
            if (outstanding == null) release.run();
            else outstanding.whenCompleteRuntime((ignored, failure) -> release.run());
            return receipt;
        }
    }
}
