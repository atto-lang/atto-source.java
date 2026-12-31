package dev.oreslang.runtime;

/** Deterministic characterization of close/retirement before deferred hook capture. */
public final class TaskCancellationDeferredLinkContractTest {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void observe(boolean closeBeforeDrain, boolean late) throws Exception {
        var source = new TaskCancellation();
        var target = new TaskCancellation();
        if (late) source.cancel("first");
        var link = late ? null : target.linkCancellationFrom(source);
        TaskCancellationDispatch.dispatch(() -> {
            var subscription = late ? target.linkCancellationFrom(source) : link;
            if (!late) require(source.cancel("first"), "cancel did not commit");
            require(source.isCancelled(), "source cancellation not published");
            require(!target.isCancelled(), "callback did not defer");
            if (closeBeforeDrain) subscription.close();
        });
        require(target.isCancelled() != closeBeforeDrain, "unexpected delivery after deferred close");
        TaskCancellationLinkReceiptTest.empty(source, target);
    }

    private static void retireBeforeDrain() throws Exception {
        var source = new TaskCancellation();
        var target = new TaskCancellation();
        target.linkCancellationFrom(source);
        TaskCancellationDispatch.dispatch(() -> {
            require(source.cancel(), "source cancellation not committed");
            target.retire();
        });
        require(!target.isCancelled(), "retired target revived");
        TaskCancellationLinkReceiptTest.empty(source, target);
    }

    public static void main(String[] args) throws Exception {
        for (boolean late : new boolean[]{false, true}) {
            observe(true, late);
            observe(false, late);
        }
        retireBeforeDrain();
        System.out.println("JAVA_DEFERRED_LINK_CHARACTERIZATION_PASS cases=5 closed_before_capture=2 controls=2 target_retirement=1");
    }
}
