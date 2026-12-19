package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class CleanupFailurePrecedenceTest {
    private static void collect(Throwable failure, Set<Throwable> seen) {
        if (!seen.add(failure)) return;
        for (Throwable suppressed : failure.getSuppressed()) collect(suppressed, seen);
    }

    @Test
    void laterVmFatalDominatesEarlierOrdinaryCleanupFailure() {
        var ordinary = new IllegalStateException("ordinary release");
        var fatal = new OutOfMemoryError("fatal release");
        assertSame(fatal, CleanupFailurePrecedence.merge(ordinary, fatal));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void firstFatalWinsAndRetainsOtherFailures() {
        var first = new LinkageError("first fatal");
        var second = new ThreadDeath();
        var ordinary = new IllegalStateException("ordinary");
        Throwable result = CleanupFailurePrecedence.merge(first, second);
        result = CleanupFailurePrecedence.merge(result, ordinary);
        assertSame(first, result);
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(result, seen);
        assertTrue(seen.containsAll(java.util.List.of(first, second, ordinary)));
        assertEquals(3, seen.size());
    }

    @Test
    void boundedAllSequencesSelectEarliestFatalAndConserveSuppressedIdentitySet() {
        for (int length = 1; length <= 4; length++) {
            for (int mask = 0; mask < (1 << length); mask++) {
                Throwable[] values = new Throwable[length];
                int expected = 0;
                for (int i = 0; i < length; i++) {
                    boolean fatal = (mask & (1 << i)) != 0;
                    values[i] = fatal
                            ? new OutOfMemoryError("fatal-" + i)
                            : new IllegalStateException("ordinary-" + i);
                    if (fatal && expected == 0 && !(values[0] instanceof Error)) expected = i;
                }
                Throwable primary = values[0];
                for (int i = 1; i < length; i++) {
                    primary = CleanupFailurePrecedence.merge(primary, values[i]);
                }
                assertSame(values[expected], primary, "length=" + length + " mask=" + mask);
                Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                collect(primary, seen);
                assertEquals(length, seen.size(), "suppressed identity loss/duplication");
                for (Throwable value : values) assertTrue(seen.contains(value));
            }
        }
    }

    @Test
    void selfMergeDoesNotCreateCircularSuppression() {
        var failure = new IllegalStateException("same");
        assertSame(failure, CleanupFailurePrecedence.merge(failure, failure));
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void repeatedCleanupThrowableIsSuppressedOnlyOnceByIdentity() {
        var primary = new IllegalStateException("primary");
        var repeated = new IllegalStateException("same cleanup object");
        assertSame(primary, CleanupFailurePrecedence.merge(primary, repeated));
        assertSame(primary, CleanupFailurePrecedence.merge(primary, repeated));
        assertArrayEquals(new Throwable[]{repeated}, primary.getSuppressed());
    }
}
