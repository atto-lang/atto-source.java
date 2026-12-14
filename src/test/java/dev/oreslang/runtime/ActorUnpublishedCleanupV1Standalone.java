package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;

/** Exhaust every subset of failures in the four-step unpublished rollback. */
final class ActorUnpublishedCleanupV1Standalone {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("rollback invariant");
    }

    public static void main(String[] args) {
        int cases = 0;
        int attempts = 0;
        for (int acquired = 0; acquired <= 4; acquired++) {
            for (int mask = 0; mask < (1 << acquired); mask++) {
                var primary = new IllegalStateException("admission");
                var order = new ArrayList<Integer>();
                var failures = new ArrayList<Throwable>();
                for (int i = acquired - 1; i >= 0; i--) {
                    final int index = i;
                    final boolean fail = (mask & (1 << i)) != 0;
                    final Throwable injected = (i & 1) == 0
                            ? new IllegalStateException("cleanup-" + i)
                            : new AssertionError("cleanup-" + i);
                    if (fail) failures.add(injected);
                    ActorUnpublishedCleanupV1.release(primary, () -> {
                        order.add(index);
                        if (fail) {
                            if (injected instanceof RuntimeException e) throw e;
                            throw (Error) injected;
                        }
                    });
                    attempts++;
                }
                check(order.size() == acquired);
                for (int i = 0; i < acquired; i++) check(order.get(i) == acquired - 1 - i);
                check(List.of(primary.getSuppressed()).equals(failures));
                cases++;
            }
        }
        var primary = new IllegalStateException("same object");
        ActorUnpublishedCleanupV1.release(primary, () -> { throw primary; });
        check(primary.getSuppressed().length == 0);
        ActorUnpublishedCleanupV1.release(primary, () -> { throw new AssertionError("later"); });
        check(primary.getSuppressed().length == 1);
        System.out.printf("PASS UNPUBLISHED_CLEANUP cases=%d attempts=%d self_suppression=1%n", cases, attempts);
    }
}
