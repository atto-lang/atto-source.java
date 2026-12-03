package dev.oreslang.runtime;

import java.util.Objects;
import java.util.Optional;

/** One-shot local restart execution receipt. No user code runs under this monitor. */
final class ManagedRestartAdmission<T> {
    private boolean admitted;
    private T replacement;

    synchronized void admit() {
        if (admitted) throw new IllegalStateException("restart already admitted");
        admitted = true;
    }

    synchronized void record(T value) {
        Objects.requireNonNull(value, "replacement");
        if (!admitted || replacement != null)
            throw new IllegalStateException("restart replacement cannot be recorded");
        replacement = value;
    }

    synchronized Optional<T> replacement() {
        return Optional.ofNullable(replacement);
    }

    synchronized void requireUnmanaged() {
        if (admitted) throw new IllegalStateException("managed restart requires runtime evidence");
    }

    synchronized void requireExactReplacement(T value) {
        if (!admitted || value == null || replacement != value)
            throw new IllegalStateException("no matching managed restart replacement");
    }
}
