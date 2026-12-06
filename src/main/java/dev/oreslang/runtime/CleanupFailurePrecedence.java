package dev.oreslang.runtime;

import java.util.Objects;

/** Fatal-aware aggregation for independent, ordered cleanup actions. */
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

    static void throwUnchecked(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException("unexpected checked cleanup failure", failure);
    }
}
