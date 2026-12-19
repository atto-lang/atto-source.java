package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import org.junit.jupiter.api.Test;

final class CleanupFailurePrecedenceTest {
    @Test
    void laterVmFatalDominatesEarlierRuntimeFailure() {
        var ordinary = new IllegalStateException("retryable close");
        var fatal = new OutOfMemoryError("fatal release");
        assertSame(fatal, CleanupFailurePrecedence.merge(ordinary, fatal));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void earlierVmFatalRemainsPrimaryAndRetainsLaterRuntimeFailure() {
        var fatal = new LinkageError("fatal first");
        var ordinary = new IllegalStateException("ordinary second");
        assertSame(fatal, CleanupFailurePrecedence.merge(fatal, ordinary));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void firstVmFatalWinsWhenTwoFatalFailuresOccur() {
        var first = new OutOfMemoryError("first fatal");
        var second = new ThreadDeath();
        assertSame(first, CleanupFailurePrecedence.merge(first, second));
        assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
    }

    @Test
    void selfMergeDoesNotCreateCircularSuppression() {
        var failure = new IllegalStateException("same failure");
        assertSame(failure, CleanupFailurePrecedence.merge(failure, failure));
        assertArrayEquals(new Throwable[0], failure.getSuppressed());
    }

    @Test
    void nativeHttpAndContextUseTheSamePrecedencePolicy() {
        var ordinary = new IllegalStateException("ordinary");
        var fatal = new OutOfMemoryError("fatal");
        assertSame(fatal, NativeHttp.mergeCleanupFailure(ordinary, fatal));
        assertSame(fatal, OresContext.mergeCloseFailure(ordinary, fatal));
    }
}
