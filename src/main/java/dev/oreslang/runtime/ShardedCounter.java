package dev.oreslang.runtime;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

/** A write-heavy counter with one atomic update per integer addition. */
public final class ShardedCounter {
    public static final int MAX_PARALLELISM = 4096;
    private static final int SHARD_WORDS = 128 / Long.BYTES;
    private static final VarHandle WORD = MethodHandles.arrayElementVarHandle(long[].class);

    private record Layout(long[][] shards, int active) {
        long[] localShard() {
            int index = (int) (Thread.currentThread().threadId() % active);
            return shards[index];
        }
    }

    private final boolean floatingPoint;
    private volatile Layout layout;

    public ShardedCounter(boolean floatingPoint, long parallelism) {
        this.floatingPoint = floatingPoint;
        int active = checkedParallelism(parallelism);
        layout = new Layout(grow(new long[0][], active), active);
    }

    public static int defaultParallelism() {
        return Math.min(Runtime.getRuntime().availableProcessors(), MAX_PARALLELISM);
    }

    public boolean floatingPoint() {
        return floatingPoint;
    }

    public void addLong(long delta) {
        if (floatingPoint) throw new IllegalStateException("expected an integer counter");
        WORD.getAndAddRelease(layout.localShard(), 0, delta);
    }

    public void addDouble(double delta) {
        if (!floatingPoint) throw new IllegalStateException("expected a floating-point counter");
        long[] shard = layout.localShard();
        long oldBits;
        long newBits;
        do {
            oldBits = (long) WORD.getOpaque(shard, 0);
            newBits = Double.doubleToRawLongBits(Double.longBitsToDouble(oldBits) + delta);
        } while (!WORD.weakCompareAndSetPlain(shard, 0, oldBits, newBits));
    }

    public int retainedShards() {
        return layout.shards.length;
    }

    /** Read one retained cell. The extent only grows across resizes. */
    public Number loadShard(long index) {
        long[][] shards = layout.shards;
        if (index < 0 || index >= shards.length) {
            throw new IllegalArgumentException("ShardedCounter shard index out of bounds");
        }
        long bits = (long) WORD.getOpaque(shards[(int) index], 0);
        if (floatingPoint) return Double.longBitsToDouble(bits);
        return bits;
    }

    public long longValue() {
        if (floatingPoint) throw new IllegalStateException("expected an integer counter");
        long total = 0;
        for (long[] shard : layout.shards) total += (long) WORD.getOpaque(shard, 0);
        return total;
    }

    public double doubleValue() {
        if (!floatingPoint) throw new IllegalStateException("expected a floating-point counter");
        double total = 0;
        for (long[] shard : layout.shards) {
            total += Double.longBitsToDouble((long) WORD.getOpaque(shard, 0));
        }
        return total;
    }

    public synchronized void setParallelism(long parallelism) {
        int active = checkedParallelism(parallelism);
        Layout previous = layout;
        if (active == previous.active) return;
        // An in-flight writer may still hold an older layout. Every layout
        // shares its existing cells and keeps inactive shards in the sum.
        layout = new Layout(grow(previous.shards, active), active);
    }

    private static int checkedParallelism(long parallelism) {
        if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
            throw new IllegalArgumentException("ShardedCounter parallelism must be in [1, "
                    + MAX_PARALLELISM + "]");
        }
        return (int) parallelism;
    }

    private static long[][] grow(long[][] existing, int active) {
        if (active <= existing.length) return existing;
        long[][] shards = Arrays.copyOf(existing, active);
        // Only the first word is used. Separate padded allocations keep those
        // words apart even when allocations are contiguous.
        for (int i = existing.length; i < shards.length; i++) shards[i] = new long[SHARD_WORDS];
        return shards;
    }
}
