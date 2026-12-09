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
            // Do not create a suppression cycle if the current aggregate
            // already directly contains the promoted fatal instance.
            if (!hasSuppressedIdentity(next, current)
                    && !hasSuppressedIdentity(current, next)) {
                next.addSuppressed(current);
            }
            return next;
        }
        if (hasSuppressedIdentity(current, next)) return current;
        if (!hasSuppressedIdentity(next, current)) current.addSuppressed(next);
        return current;
    }

    /** Avoid duplicate direct suppression when independent cleanup stages reuse one failure object. */
    private static boolean hasSuppressedIdentity(Throwable parent, Throwable candidate) {
        for (Throwable suppressed : parent.getSuppressed()) {
            if (suppressed == candidate) return true;
        }
        return false;
    }

    static void throwUnchecked(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException("unexpected checked cleanup failure", failure);
    }
}
