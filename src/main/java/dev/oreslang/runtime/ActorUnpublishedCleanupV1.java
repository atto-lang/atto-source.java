package dev.oreslang.runtime;

/** Preserve the primary admission failure while attempting each cleanup step.
 * Callers own resource ordering and must invoke this only for acquired resources. */
final class ActorUnpublishedCleanupV1 {
    private ActorUnpublishedCleanupV1() { }

    static void release(Throwable primary, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error failure) {
            if (failure != primary) primary.addSuppressed(failure);
        }
    }
}
