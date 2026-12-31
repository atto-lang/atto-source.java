package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * Several upstream iterators behind one Stream pull (Stream.merge, Stream.zip).
 *
 * <p>Polled only by the single pull task of the enclosing StreamPipeline, so it
 * needs no locking and starts no work of its own. It opens at most one pull per
 * source. A Future returned by {@link #poll} only signals "poll again".</p>
 */
abstract class CombinedStreams {
    final List<AsyncPull<?>> sources;
    final OresFuture<?>[] pending;

    private CombinedStreams(List<AsyncPull<?>> sources) {
        this.sources = List.copyOf(sources);
        this.pending = new OresFuture<?>[sources.size()];
    }

    /** A Step, or a Future to wait for. Throws a source's failure. */
    abstract Object poll();

    /** Open source {@code i}'s pull if needed; its Step once settled, else null. */
    final GeneratorRuntime.Step<?> tryStep(int i) {
        if (pending[i] == null) pending[i] = sources.get(i).nextStep();
        if (!pending[i].isDone()) return null;
        OresFuture<?> settled = pending[i];
        pending[i] = null;
        return (GeneratorRuntime.Step<?>) settled.join();
    }

    /**
     * Revoke open pulls so a cancelled consumer leaves no reader behind that
     * could take a later item. A pull that already settled keeps its item.
     */
    final void interrupt() {
        for (int i = 0; i < pending.length; i++) {
            if (pending[i] != null && !pending[i].isDone()) {
                pending[i].cancel(false);
                pending[i] = null;
            }
        }
    }

    final void closeInto(Collection<OresFuture<Void>> closes) {
        for (AsyncPull<?> source : sources) closes.add(source.closeAsync());
    }

    /** First ready item wins; the scan start rotates so no ready source starves. */
    static final class Merge extends CombinedStreams {
        private final boolean[] ended;
        private int start;

        Merge(List<AsyncPull<?>> sources) {
            super(sources);
            ended = new boolean[sources.size()];
        }

        @Override
        Object poll() {
            int count = sources.size();
            for (int offset = 0; offset < count; offset++) {
                int i = (start + offset) % count;
                if (ended[i]) continue;
                GeneratorRuntime.Step<?> step = tryStep(i);
                if (step == null) continue;
                if (step.done()) {
                    ended[i] = true;
                    continue;
                }
                start = (i + 1) % count;
                return step;
            }
            ArrayList<OresFuture<?>> open = new ArrayList<>(count);
            for (OresFuture<?> pull : pending) if (pull != null) open.add(pull);
            if (open.isEmpty()) return GeneratorRuntime.Step.doneStep();
            return open.size() == 1 ? open.getFirst() : OresFutures.race(open);
        }
    }

    /** Pull left to right, one source at a time; end with the shortest. */
    static final class Zip extends CombinedStreams {
        private final Function<List<Object>, Object> tuple;
        private final ArrayList<Object> row = new ArrayList<>();
        private boolean ended;

        Zip(List<AsyncPull<?>> sources, Function<List<Object>, Object> tuple) {
            super(sources);
            this.tuple = tuple;
        }

        @Override
        Object poll() {
            while (!ended && row.size() < sources.size()) {
                int i = row.size();
                GeneratorRuntime.Step<?> step = tryStep(i);
                if (step == null) return pending[i];
                if (step.done()) ended = true;
                else row.add(step.value());
            }
            if (ended) {
                row.clear();
                return GeneratorRuntime.Step.doneStep();
            }
            Object value = tuple.apply(List.copyOf(row));
            row.clear();
            return GeneratorRuntime.Step.yielded(value);
        }
    }
}
