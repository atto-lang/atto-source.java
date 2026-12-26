package dev.oreslang.runtime;

/**
 * Runtime contract behind guest {@code AsyncIterator<T>}: a single-consumer
 * asynchronous pull with at most one outstanding {@code next} (atto-spec
 * language/iterator-stream-lazy-v1.md).
 */
public interface AsyncPull<T> {
    /** Yields one item or DONE. DONE and failures are sticky. */
    OresFuture<GeneratorRuntime.Step<T>> nextStep();

    /** Memoized close receipt; never parks the caller. */
    OresFuture<Void> closeAsync();
}
