package dev.oreslang.runtime;

import java.util.Objects;

/** What {@code trap!} yields in compiled code: the value, or the ordinary error that replaced it. */
public final class CompiledResult {
    private static final class NoPanicHere extends RuntimeException { }

    private final Object value;
    private final RuntimeException failure;

    private CompiledResult(Object value, RuntimeException failure) { this.value = value; this.failure = failure; }

    public static CompiledResult ok(Object value) { return new CompiledResult(value, null); }

    /** Rethrows a panic, a cancellation or a runtime fault: no {@code trap!} catches one. */
    public static CompiledResult err(Throwable raised) {
        Throwable cause = OresFuture.unwrap(raised);
        if (cause instanceof RuntimeException ordinary
                && TrapFailurePolicy.isTrappable(ordinary, NoPanicHere.class))
            return new CompiledResult(null, ordinary);
        if (cause instanceof RuntimeException fatal) throw fatal;
        if (cause instanceof Error fatal) throw fatal;
        throw new IllegalStateException("compiled operation failed", cause);
    }

    /** An operation that failed before it returned its future still parks its caller once. */
    public static OresFuture<Object> refused(RuntimeException raised) {
        err(raised);
        OresFuture<Object> future = new OresFuture<>(() -> false, () -> { });
        future.failFromRuntime(raised);
        return future;
    }

    public static CompiledResult resumed(OresScheduler.Resume resume) {
        return resume.failure() == null ? ok(resume.value()) : err(resume.failure());
    }

    public boolean isErr() { return failure != null; }

    public Object unwrap() {
        if (failure != null) throw GuestOrdinaryThrow.signal(GuestErrorValue.resultUnwrap(
                failure instanceof GuestOrdinaryThrow guest ? guest.error() : failure.getClass().getSimpleName()));
        return value;
    }

    public <T> T unwrap(Class<T> type) { return Objects.requireNonNull(type.cast(unwrap())); }
}
