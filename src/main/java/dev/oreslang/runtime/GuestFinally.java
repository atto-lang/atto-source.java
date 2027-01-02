package dev.oreslang.runtime;

/**
 * The rules for {@code catch} and {@code finally} in directly compiled code.
 * They give the same results as the interpreter.
 */
public final class GuestFinally {
    /** Starts the message of the panic for a second error inside an actor. */
    public static final String SECOND_ERROR = "finally failed while another error was on its way: ";

    private GuestFinally() { }

    /** A panic inside an actor runs no guest cleanup. */
    public static boolean skipped(Throwable pending) {
        return pending != null && ActorRuntime.currentActorId().isPresent()
                && TrapFailurePolicy.isPanic(pending, CompiledPanic.class);
    }

    /**
     * The failure that goes on when a {@code finally} body itself fails with {@code cleanup}.
     * It replaces an ordinary error that was already on its way, and nothing stronger. The
     * other failure is kept as suppressed. Inside an actor two ordinary errors are a panic.
     */
    public static RuntimeException failed(Throwable pending, Throwable cleanup) {
        if (pending == null || pending == cleanup) throw raise(cleanup);
        boolean ordinary = pending instanceof RuntimeException failure
                && TrapFailurePolicy.isTrappable(failure, CompiledPanic.class);
        if (ordinary && ActorRuntime.currentActorId().isPresent() && cleanup instanceof RuntimeException second
                && TrapFailurePolicy.isTrappable(second, CompiledPanic.class)) {
            throw new CleanupPanic(pending, second);
        }
        Throwable primary = ordinary ? cleanup : pending;
        primary.addSuppressed(ordinary ? pending : cleanup);
        throw raise(primary);
    }

    /** Whether a guest {@code catch} may take {@code failure}. Two failures at once are not an ordinary error. */
    public static boolean catches(GuestOrdinaryThrow failure) {
        return failure.getSuppressed().length == 0
                || TrapFailurePolicy.isGuestCatchable(failure, CompiledPanic.class);
    }

    /** Ends the actor: a {@code finally} failed while another error was on its way. */
    static final class CleanupPanic extends RuntimeException implements UntrappableTaskFailure {
        CleanupPanic(Throwable pending, Throwable second) {
            super(SECOND_ERROR + second.getMessage(), null, true, false);
            addSuppressed(pending);
            addSuppressed(second);
        }
    }

    private static RuntimeException raise(Throwable failure) {
        if (failure instanceof Error error) throw error;
        throw (RuntimeException) failure;
    }
}
