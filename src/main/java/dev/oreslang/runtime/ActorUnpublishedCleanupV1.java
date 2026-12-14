package dev.oreslang.runtime;

/** Preserve the primary admission failure while attempting each cleanup step.
 * Callers own resource ordering and must invoke this only for acquired resources. */
final class ActorUnpublishedCleanupV1 {
    private ActorUnpublishedCleanupV1() { }

    static boolean release(Throwable primary, Runnable cleanup) {
        try {
            cleanup.run();
            return true;
        } catch (RuntimeException | Error failure) {
            if (failure != primary) primary.addSuppressed(failure);
            return false;
        }
    }

    /** Allocated before the actor slot is charged. Runtime lifecycle lock owns
     * the ticket; a quarantined ticket has no automatic retry/refund authority. */
    static final class Ticket {
        private final Runnable[] failed = new Runnable[4];
        private int failures;
        private boolean uncertain;
        Ticket next;
        Throwable admissionFailure;
        Object retainedOwner;

        void releaseOwned(Throwable primary, Runnable cleanup) {
            try {
                cleanup.run();
            } catch (RuntimeException | Error failure) {
                // Record uncertainty before diagnostics: even self-suppression
                // or a failure allocating diagnostic metadata cannot refund.
                uncertain = true;
                if (failures < failed.length) failed[failures++] = cleanup;
                if (failure != primary) primary.addSuppressed(failure);
            }
        }

        void markUncertain() { uncertain = true; }
        boolean refundable() { return !uncertain; }
        int retainedFailures() { return failures; }
    }
}
