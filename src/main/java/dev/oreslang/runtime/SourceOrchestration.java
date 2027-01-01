package dev.oreslang.runtime;

/** Links work that the evaluator starts to the Task that is running now. */
public final class SourceOrchestration {
    private SourceOrchestration() { }

    /**
     * Structured ownership for a runtime-started operation: cancelling the
     * tracked Task that is running now cancels {@code handle}. The link is
     * released once {@code handle} physically retires.
     */
    public static void cancelWithCurrentTask(TaskHandle<?> handle, String reason) {
        AutoCloseable link = TaskHandle.onCurrentTaskCancellation(() -> handle.cancel(reason));
        if (link != null) handle.getDone().whenCompleteRuntime((value, failure) -> closeQuietly(link));
    }

    private static void closeQuietly(AutoCloseable link) {
        if (link == null) return;
        try {
            link.close();
        } catch (Exception ignored) {
            // Subscription.close() is declared without checked exceptions.
        }
    }
}
