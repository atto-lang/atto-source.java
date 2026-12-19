package dev.oreslang.runtime;

/**
 * One monotonic publication marker for an entire cancellation transaction.
 * Construct and stage under the graph lock; commit only after all nodes
 * have been staged and authority updates have completed.
 */
final class TaskCancellationBatch {
    private final String reason;
    private volatile boolean committed;

    TaskCancellationBatch(String reason) {
        this.reason = java.util.Objects.requireNonNull(reason);
    }

    String reasonIfCommitted() {
        return committed ? reason : null;
    }

    void commit() {
        committed = true;
    }
}
