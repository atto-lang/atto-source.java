package dev.oreslang.runtime;

import java.util.concurrent.atomic.AtomicLong;

/** Non-recycling positive CONTROL identities; MAX_VALUE is an exhausted sentinel. */
final class SupervisorControlIdentityV1 {
    private SupervisorControlIdentityV1() {}

    static long reserve(AtomicLong next) {
        for (;;) {
            long current = next.get();
            if (current < 2L || current == Long.MAX_VALUE) {
                throw new IllegalStateException("supervisor CONTROL identities exhausted");
            }
            if (next.compareAndSet(current, current + 1L)) return current;
        }
    }
}
