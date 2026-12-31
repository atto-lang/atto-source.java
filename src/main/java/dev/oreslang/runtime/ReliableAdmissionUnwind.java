package dev.oreslang.runtime;

import java.util.List;
import java.util.function.Consumer;

/** Best-effort settlement of already-owned reservations; never retries effects. */
final class ReliableAdmissionUnwind {
    private ReliableAdmissionUnwind() { }

    static void attempt(Throwable primary, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error failure) {
            if (failure != primary) primary.addSuppressed(failure);
        }
    }

    static <T> void releaseFrom(List<T> entries, int start,
                                Consumer<? super T> release, Throwable primary) {
        for (int i = start; i < entries.size(); i++) {
            T entry = entries.get(i);
            attempt(primary, () -> release.accept(entry));
        }
    }
}
