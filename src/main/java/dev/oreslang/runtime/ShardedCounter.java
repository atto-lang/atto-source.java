package dev.oreslang.runtime;

/** Routes hosted counter updates through the active Atto carrier pool. */
public final class ShardedCounter extends CounterStorage {
    public ShardedCounter(boolean floatingPoint) {
        super(floatingPoint, defaultParallelism(), true);
    }

    public ShardedCounter(boolean floatingPoint, long width) {
        super(floatingPoint, width, false);
    }

    @Override protected int workerCount() { return defaultParallelism(); }

    @Override protected int workerSlot() {
        int slot = NativeCarrierExecutor.currentCarrierSlot();
        return slot < 0 ? LocalityCarrierPool.currentCarrierSlot() : slot;
    }

    public static int defaultParallelism() {
        int carriers = NativeCarrierExecutor.currentCarrierCount();
        if (carriers == 0) carriers = LocalityCarrierPool.currentCarrierCount();
        if (carriers > 0) return Math.min(carriers, MAX_PARALLELISM);
        return Math.min(Runtime.getRuntime().availableProcessors(), MAX_PARALLELISM);
    }
}
