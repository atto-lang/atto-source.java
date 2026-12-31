package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Guest {@code Stream<T>}: an immutable, lazy descriptor of a source plus
 * operators. The source is a borrowed channel ({@code Stream.from_ch}) or
 * several other Streams ({@code Stream.merge}, {@code Stream.zip}).
 *
 * <p>A demand-driven readable view, not a buffer: nothing is read until an
 * iterator is pulled, so channel backpressure reaches the producer unchanged.
 * One iterator at a time holds a channel source's exclusive read lease. Closing
 * it cancels its pending read, never the channel. Other direct readers of the
 * channel still compete for items; this is work sharing, not broadcast.</p>
 */
public final class ChannelStream<T> {
    private static final int MAX_STAGES = 256;
    public static final int MAX_SOURCES = 64;

    private sealed interface Source { }

    /** Shared by every Stream derived from the same from_ch call. */
    private record ChannelSource<T>(ChannelRuntime.Channel<T> channel,
            AtomicReference<ChannelIterator<T>> lease) implements Source { }

    private record MergeSource(List<ChannelStream<?>> streams) implements Source { }

    private record ZipSource(List<ChannelStream<?>> streams,
            java.util.function.Function<List<Object>, Object> tuple) implements Source { }

    private final Source source;
    private final List<StreamPipeline.Stage> stages;

    public ChannelStream(ChannelRuntime.Channel<T> channel) {
        this(new ChannelSource<>(Objects.requireNonNull(channel, "channel"), new AtomicReference<>()), List.of());
    }

    private ChannelStream(Source source, List<StreamPipeline.Stage> stages) {
        this.source = source;
        this.stages = stages;
    }

    public static ChannelStream<Object> merge(List<ChannelStream<?>> streams) {
        return new ChannelStream<>(new MergeSource(bounded(streams, 1, "Stream.merge")), List.of());
    }

    public static ChannelStream<Object> zip(List<ChannelStream<?>> streams,
            java.util.function.Function<List<Object>, Object> tuple) {
        return new ChannelStream<>(new ZipSource(bounded(streams, 2, "Stream.zip"),
                Objects.requireNonNull(tuple, "tuple")), List.of());
    }

    private static List<ChannelStream<?>> bounded(List<ChannelStream<?>> streams, int minimum, String operation) {
        if (streams.size() < minimum || streams.size() > MAX_SOURCES) {
            throw new IllegalArgumentException(operation + " requires " + minimum + " to " + MAX_SOURCES
                    + " Streams; got " + streams.size());
        }
        return List.copyOf(streams);
    }

    /** A new lazy descriptor; reads nothing and runs no callback. */
    public ChannelStream<T> with(StreamPipeline.Stage stage) {
        if (stages.size() == MAX_STAGES) {
            throw new IllegalArgumentException("Stream pipeline exceeds " + MAX_STAGES + " stages");
        }
        ArrayList<StreamPipeline.Stage> next = new ArrayList<>(stages);
        next.add(Objects.requireNonNull(stage, "stage"));
        return new ChannelStream<>(source, List.copyOf(next));
    }

    /** Whether pulling starts a scheduler task; a bare channel read does not. */
    public boolean needsScheduler() {
        return !stages.isEmpty() || !(source instanceof ChannelSource<?>);
    }

    /** Acquire every lease this Stream needs and start its pipeline. */
    public AsyncPull<?> iterate(OresScheduler scheduler) {
        return needsScheduler() ? pipeline(scheduler) : acquire((ChannelSource<?>) source);
    }

    public TaskHandle<Object> fold(OresScheduler scheduler, Object initial, StreamPipeline.Callback callback) {
        return pipeline(scheduler).fold(initial, callback);
    }

    public TaskHandle<Object> collect(OresScheduler scheduler, long maxItems,
            java.util.function.Function<List<Object>, Object> success,
            java.util.function.LongFunction<Object> overflow) {
        return pipeline(scheduler).collect(maxItems, success, overflow);
    }

    private StreamPipeline pipeline(OresScheduler scheduler) {
        return switch (source) {
            case ChannelSource<?> channel -> new StreamPipeline(scheduler, acquire(channel), stages);
            case MergeSource merge -> new StreamPipeline(scheduler,
                    new CombinedStreams.Merge(open(merge.streams(), scheduler)), stages);
            case ZipSource zip -> new StreamPipeline(scheduler,
                    new CombinedStreams.Zip(open(zip.streams(), scheduler), zip.tuple()), stages);
        };
    }

    /** All or nothing: a refused lease releases the ones already taken. */
    private static List<AsyncPull<?>> open(List<ChannelStream<?>> streams, OresScheduler scheduler) {
        ArrayList<AsyncPull<?>> opened = new ArrayList<>(streams.size());
        try {
            for (ChannelStream<?> stream : streams) opened.add(stream.iterate(scheduler));
        } catch (RuntimeException | Error refused) {
            for (AsyncPull<?> iterator : opened) iterator.closeAsync();
            throw refused;
        }
        return opened;
    }

    /** Acquire the exclusive read lease; it is released by closing the iterator. */
    private static <T> ChannelIterator<T> acquire(ChannelSource<T> source) {
        ChannelIterator<T> iterator = new ChannelIterator<>(source);
        if (!source.lease().compareAndSet(null, iterator)) {
            throw new IllegalStateException(
                    "E_STREAM_LEASE: Stream already has an active iterator; close it before calling async_iter again");
        }
        return iterator;
    }

    public static final class ChannelIterator<T> implements AsyncPull<T> {
        private final ChannelSource<T> origin;
        private final AsyncSequences.Cursor<T> cursor;
        private final Object lock = new Object();
        private OresFuture<GeneratorRuntime.Step<T>> pending;
        private OresFuture<Void> closing;

        private ChannelIterator(ChannelSource<T> origin) {
            this.origin = origin;
            this.cursor = AsyncSequences.fromChannel(origin.channel());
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
                origin.lease().compareAndSet(this, null);
                receipt.completeFromRuntime(null);
            };
            if (outstanding == null) release.run();
            else outstanding.whenCompleteRuntime((ignored, failure) -> release.run());
            return receipt;
        }
    }
}
