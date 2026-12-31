package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

/** Host reference, not a guest numeric or scheduler contract. */
public final class FixedTreeF64Reduction {
    private FixedTreeF64Reduction() {}

    /** The caller owns the executor and must not invoke from its saturated worker pool.
     *  The input must remain stable during the initial snapshot. */
    public static double sum(double[] values, int workers, ExecutorService executor)
            throws InterruptedException, ExecutionException {
        Objects.requireNonNull(values);
        Objects.requireNonNull(executor);
        if (workers < 1 || workers > 256) throw new IllegalArgumentException("invalid worker count");
        double[] level = values.clone();
        if (level.length == 0) return 0.0;
        while (level.length > 1) {
            final double[] current = level;
            final int pairs = current.length / 2;
            final double[] next = new double[pairs + current.length % 2];
            var tasks = new ArrayList<Callable<Void>>();
            for (int w=0; w<workers; w++) {
                var range = ParallelPartition.split(pairs, workers, w);
                if (range.begin() == range.end()) continue;
                tasks.add(() -> {
                    for (int i=Math.toIntExact(range.begin()); i<range.end(); i++) {
                        next[i] = current[2*i] + current[2*i+1];
                    }
                    return null;
                });
            }
            for (var task : executor.invokeAll(tasks)) task.get();
            if (current.length % 2 != 0) next[pairs] = current[current.length-1];
            level = next;
        }
        return level[0];
    }
}
