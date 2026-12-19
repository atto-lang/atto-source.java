package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class ChannelRuntimeCompletionPrecedenceTest {
    @Test
    void laterVmFatalDominatesEarlierOrdinaryCompletionFailure() {
        var ordinary = new IllegalStateException("ordinary completion");
        var fatal = new OutOfMemoryError("fatal completion");

        OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class,
                () -> ChannelRuntime.runCompletions(List.of(
                        () -> { throw ordinary; },
                        () -> { throw fatal; })));

        assertSame(fatal, thrown);
        assertArrayEquals(new Throwable[]{ordinary}, thrown.getSuppressed());
    }

    @Test
    void firstVmFatalRemainsPrimaryAndRetainsLaterFailures() {
        var fatal = new LinkageError("first fatal");
        var ordinary = new IllegalStateException("later ordinary");
        var threadDeath = new ThreadDeath();

        LinkageError thrown = assertThrows(LinkageError.class,
                () -> ChannelRuntime.runCompletions(List.of(
                        () -> { throw fatal; },
                        () -> { throw ordinary; },
                        () -> { throw threadDeath; })));

        assertSame(fatal, thrown);
        assertArrayEquals(new Throwable[]{ordinary, threadDeath}, thrown.getSuppressed());
    }

    @Test
    void allCompletionActionsRunAfterEarlierFailures() {
        AtomicInteger completed = new AtomicInteger();
        assertThrows(OutOfMemoryError.class,
                () -> ChannelRuntime.runCompletions(List.of(
                        () -> { throw new IllegalStateException("ordinary"); },
                        () -> { throw new OutOfMemoryError("fatal"); },
                        completed::incrementAndGet)));
        assertEquals(1, completed.get());
    }

    @Test
    void repeatedFailureIdentityIsNotSuppressedTwice() {
        var ordinary = new IllegalStateException("reused");
        var fatal = new OutOfMemoryError("fatal");
        assertSame(fatal, assertThrows(OutOfMemoryError.class,
                () -> ChannelRuntime.runCompletions(List.of(
                        () -> { throw ordinary; },
                        () -> { throw ordinary; },
                        () -> { throw fatal; }))));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void sameThrowableDoesNotSelfSuppress() {
        var failure = new IllegalStateException("same object");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> ChannelRuntime.runCompletions(List.of(
                        () -> { throw failure; },
                        () -> { throw failure; }))));
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void requiredFollowUpPromotesLaterVmFatalOverEarlierOrdinaryFailure() {
        var ordinary = new IllegalStateException("earlier");
        var fatal = new OutOfMemoryError("follow-up");
        assertSame(fatal, assertThrows(OutOfMemoryError.class,
                () -> ChannelRuntime.runAfterPreservingFailure(
                        ordinary, () -> { throw fatal; })));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void requiredFollowUpRetainsExistingFatalPrimary() {
        var fatal = new LinkageError("primary");
        var ordinary = new IllegalStateException("follow-up");
        assertDoesNotThrow(() -> ChannelRuntime.runAfterPreservingFailure(
                fatal, () -> { throw ordinary; }));
        assertArrayEquals(new Throwable[]{ordinary}, fatal.getSuppressed());
    }

    @Test
    void requiredFollowUpPropagatesFailureWhenNoPrimaryExists() {
        var failure = new IllegalStateException("only failure");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> ChannelRuntime.runAfterPreservingFailure(
                        null, () -> { throw failure; })));
    }
}
