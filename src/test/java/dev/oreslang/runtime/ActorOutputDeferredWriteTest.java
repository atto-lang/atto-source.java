package dev.oreslang.runtime;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
final class ActorOutputDeferredWriteTest {
    @Test
    void committedRendezvousPublishesOutsideCallerMonitorAndCannotBeCancelled() throws Exception {
        var channel = new ChannelRuntime.Channel<Integer>(0);
        var waiting = channel.readAsync();
        Object authority = new Object();
        var callbacks = new AtomicInteger();
        var held = new AtomicReference<Boolean>();
        waiting.whenCompleteRuntime((value, failure) -> {
            held.set(Thread.holdsLock(authority));
            callbacks.incrementAndGet();
        });
        var publication = new ChannelRuntime.DeferredCommit();
        try (publication) {
            synchronized (authority) {
                assertTrue(channel.tryWriteDeferred(42, publication));
                assertEquals(0, channel.pendingRegistrations());
                assertFalse(waiting.isDone());
                assertFalse(waiting.cancel(false));
                assertEquals(0, callbacks.get());
            }
        }
        assertEquals(42, waiting.get(5, TimeUnit.SECONDS));
        assertEquals(Boolean.FALSE, held.get());
        assertEquals(1, callbacks.get());
        publication.close();
        assertEquals(1, callbacks.get());
        assertThrows(IllegalStateException.class, () -> channel.tryWriteDeferred(43, publication));
        assertEquals(0, channel.pendingRegistrations());
    }

    @Test
    void fullAndClosedResultsAreNotAcceptedAndLeaveNoRegistration() {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertTrue(channel.tryWriteDeferred(11, publication));
        }
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertFalse(channel.tryWriteDeferred(22, publication));
        }
        assertEquals(0, channel.pendingRegistrations());
        channel.close();
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertThrows(CompletionException.class, () -> channel.tryWriteDeferred(33, publication));
        }
        assertEquals(11, channel.tryRead().orElseThrow());
        assertEquals(0, channel.size());
        assertEquals(0, channel.pendingRegistrations());
    }

    @Test
    void cancellationBeforeCommitDoesNotConsumeTheNextValue() throws Exception {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var cancelled = channel.readAsync();
        assertTrue(cancelled.cancel(false));
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertTrue(channel.tryWriteDeferred(17, publication));
        }
        assertTrue(cancelled.isCancelled());
        assertEquals(17, channel.readAsync().get(5, TimeUnit.SECONDS));
        assertEquals(0, channel.size());
    }

    @Test
    void deferredReadCommitsBeforeWriterNotificationAndReleasesCallerMonitor() throws Exception {
        var channel = new ChannelRuntime.Channel<Integer>(0);
        var writer = channel.writeAsync(29);
        Object authority = new Object();
        var callbacks = new AtomicInteger();
        var held = new AtomicReference<Boolean>();
        writer.whenCompleteRuntime((value, failure) -> {
            held.set(Thread.holdsLock(authority));
            callbacks.incrementAndGet();
        });
        var publication = new ChannelRuntime.DeferredCommit();
        try (publication) {
            synchronized (authority) {
                assertEquals(29, channel.tryReadDeferred(publication).orElseThrow());
                assertEquals(0, channel.pendingRegistrations());
                assertFalse(writer.isDone());
                assertFalse(writer.cancel(false));
                assertEquals(0, callbacks.get());
            }
        }
        writer.get(5, TimeUnit.SECONDS);
        assertEquals(Boolean.FALSE, held.get());
        assertEquals(1, callbacks.get());
        publication.close();
        assertEquals(1, callbacks.get());
        assertThrows(IllegalStateException.class, () -> channel.tryReadDeferred(publication));
    }

    @Test
    void deferredReadPreservesBufferedOrderAndClosedFailure() throws Exception {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertTrue(channel.tryReadDeferred(publication).isEmpty());
        }
        assertTrue(channel.tryWrite(11));
        var writer = channel.writeAsync(22);
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertEquals(11, channel.tryReadDeferred(publication).orElseThrow());
            assertFalse(writer.isDone());
            assertFalse(writer.cancel(false));
        }
        writer.get(5, TimeUnit.SECONDS);
        var failure = new IllegalArgumentException("terminal");
        channel.close(failure);
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            assertEquals(22, channel.tryReadDeferred(publication).orElseThrow());
        }
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            var observed = assertThrows(CompletionException.class,
                    () -> channel.tryReadDeferred(publication));
            assertInstanceOf(ChannelRuntime.ChannelClosedException.class, observed.getCause());
            assertSame(failure, observed.getCause().getCause());
        }
        assertEquals(0, channel.pendingRegistrations());
        assertEquals(0, channel.size());
    }
}
