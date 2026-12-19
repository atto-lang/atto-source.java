package dev.oreslang.runtime;

import java.util.Objects;

/**
 * Deterministic failure precedence for independent cleanup actions.
 * VM-fatal errors must not be hidden as suppressed under ordinary failures.
 */
final class CleanupFailurePrecedence {
    private CleanupFailurePrecedence() { }

    static boolean isVmFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    static Throwable merge(Throwable current, Throwable next) {
        Objects.requireNonNull(next, "next");
        if (current == null || current == next) return current == null ? next : current;
        if (isVmFatal(next) && !isVmFatal(current)) {
            next.addSuppressed(current);
            return next;
        }
        current.addSuppressed(next);
        return current;
    }
}
