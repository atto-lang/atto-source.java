package dev.oreslang.runtime;

import java.util.Objects;
import java.util.Optional;

/** One-shot local restart execution receipt. No user code runs under this monitor. */
final class ManagedRestartAdmission<T> {
    private boolean admitted;
    private boolean deferred;
    private T replacement;
    private ManagedRestartConstructionFailure constructionFailure;

    synchronized void admit() {
        if (admitted) throw new IllegalStateException("restart already admitted");
        admitted = true;
        deferred = false;
    }

    /** Pre-execution capacity rejection only; the caller has not run a factory. */
    synchronized void defer() {
        if (admitted) throw new IllegalStateException("restart already admitted");
        deferred = true;
    }

    synchronized void requireDeferred() {
        if (!deferred || admitted)
            throw new IllegalStateException("restart is not proven deferred");
    }

    synchronized void requireAdmittedUnrecorded() {
        if (!admitted || replacement != null || constructionFailure != null)
            throw new IllegalStateException("restart has no unrecorded execution admission");
    }

    synchronized void record(T value) {
        Objects.requireNonNull(value, "replacement");
        requireAdmittedUnrecorded();
        replacement = value;
    }

    synchronized void rejectBeforeConstruction(ManagedRestartConstructionFailure reason) {
        Objects.requireNonNull(reason, "reason");
        requireAdmittedUnrecorded();
        constructionFailure = reason;
    }

    synchronized Optional<ManagedRestartConstructionFailure> constructionFailure() {
        return Optional.ofNullable(constructionFailure);
    }

    synchronized void requireConstructionFailure() {
        if (constructionFailure == null)
            throw new IllegalStateException("no fenced preconstruction rejection");
    }

    synchronized Optional<T> replacement() {
        return Optional.ofNullable(replacement);
    }

    synchronized void requireUnmanaged() {
        if (admitted || deferred) throw new IllegalStateException("managed restart requires runtime evidence");
    }

    synchronized void requireExactReplacement(T value) {
        if (!admitted || value == null || replacement != value)
            throw new IllegalStateException("no matching managed restart replacement");
    }
}
