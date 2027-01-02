package dev.oreslang.runtime;

/**
 * The rules for {@code catch} and {@code finally} in directly compiled code.
 * They give the same results as the interpreter.
 */
public final class GuestFinally {
    private GuestFinally() { }

    /** A panic inside an actor runs no guest cleanup. Stack exhaustion is the only panic compiled code can raise. */
    public static boolean skipped(Throwable pending) {
        return pending != null && ActorRuntime.currentActorId().isPresent()
                && TrapFailurePolicy.isPanic(pending, LogicalStackOverflowException.class);
    }

    /**
     * The failure that goes on when a {@code finally} body itself fails with {@code cleanup}.
     * It replaces an ordinary error that was already on its way, and nothing stronger. The
     * other failure is kept as suppressed, and {@link #catches} then refuses both.
     */
    public static RuntimeException failed(Throwable pending, Throwable cleanup) {
        if (pending == null || pending == cleanup) throw raise(cleanup);
        boolean ordinary = pending instanceof RuntimeException failure
                && TrapFailurePolicy.isTrappable(failure, LogicalStackOverflowException.class);
        Throwable primary = ordinary ? cleanup : pending;
        primary.addSuppressed(ordinary ? pending : cleanup);
        throw raise(primary);
    }

    /** Whether a guest {@code catch} may take {@code failure}. Two failures at once are not an ordinary error. */
    public static boolean catches(GuestOrdinaryThrow failure) {
        return failure.getSuppressed().length == 0
                || TrapFailurePolicy.isGuestCatchable(failure, LogicalStackOverflowException.class);
    }

    private static RuntimeException raise(Throwable failure) {
        if (failure instanceof Error error) throw error;
        throw (RuntimeException) failure;
    }
}
