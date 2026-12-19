package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.channels.Channel;
import java.nio.channels.Pipe;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorPhysicalChannelLeaseTest {
    private static final class PipePair implements AutoCloseable {
        final Pipe pipe = Pipe.open();
        PipePair() throws IOException {}
        public void close() throws IOException {
            try (var source = pipe.source(); var sink = pipe.sink()) {}
        }
    }
    @Test
    void twoChannelLeasesJoinActualActorDone() throws Exception {
        try (var runtime = new ActorRuntime();
             var firstPipe = new PipePair(); var secondPipe = new PipePair()) {
            var first = firstPipe.pipe.source(); var second = secondPipe.pipe.source();
            var actor = runtime.<Integer>spawn(() -> (message, context) -> {});
            actor.getReady().get(5, TimeUnit.SECONDS);
            try (var a = ActorPhysicalChannelLease.enroll(runtime, actor, first);
                 var b = ActorPhysicalChannelLease.enroll(runtime, actor, second)) {
                var timeout = assertThrows(IllegalStateException.class, actor::stop);
                assertTrue(timeout.getMessage().contains("did not finalize within the stop deadline"));
                assertFalse(actor.awaitTermination(0, TimeUnit.NANOSECONDS));
                a.close();
                assertFalse(first.isOpen());
                a.close();
                assertFalse(actor.tryClaimCleanRetirement(actor.address()));
                b.close();
                assertFalse(second.isOpen());
                assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
                assertTrue(actor.tryClaimCleanRetirement(actor.address()));
            }
        }
    }

    @Test
    void actorCallerDeniedBeforePhysicalCloseAndHostCanRetry() throws Exception {
        try (var runtime = new ActorRuntime(); var pipe = new PipePair()) {
            var leaseRef = new java.util.concurrent.atomic.AtomicReference<ActorPhysicalChannelLease>();
            var result = new java.util.concurrent.CompletableFuture<Throwable>();
            var actor = runtime.<Integer>spawnShared(() -> (message, context) -> {
                try { leaseRef.get().close(); result.complete(null); }
                catch (Throwable ex) { result.complete(ex); }
            });
            actor.getReady().get(5, TimeUnit.SECONDS);
            var source = pipe.pipe.source();
            try (var lease = ActorPhysicalChannelLease.enroll(runtime, actor, source)) {
                leaseRef.set(lease);
                actor.send(1);
                assertInstanceOf(SecurityException.class, result.get(5, TimeUnit.SECONDS));
                assertTrue(source.isOpen());
                assertThrows(IllegalStateException.class, actor::stop);
                assertFalse(actor.awaitTermination(0, TimeUnit.NANOSECONDS));
                lease.close();
                assertFalse(source.isOpen());
                assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
                assertTrue(actor.tryClaimCleanRetirement(actor.address()));
            }
        }
    }

    @Test
    void blockedPhysicalCloseCannotPublishRetirement() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runtime = new ActorRuntime(); var worker = Executors.newSingleThreadExecutor()) {
            var actor = runtime.<Integer>spawn(() -> (message, context) -> {});
            actor.getReady().get(5, TimeUnit.SECONDS);
            var channel = new Channel() {
                private volatile boolean open = true;
                public boolean isOpen() { return open; }
                public void close() throws IOException {
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test timeout");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt(); throw new IOException(ex);
                    }
                    open = false;
                }
            };
            var lease = ActorPhysicalChannelLease.enroll(runtime, actor, channel);
            var future = worker.submit(() -> { lease.close(); return true; });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(IOException.class, lease::close);
                assertThrows(IllegalStateException.class, actor::stop);
                assertTrue(channel.isOpen());
                assertFalse(actor.awaitTermination(0, TimeUnit.NANOSECONDS));
            } finally { release.countDown(); }
            assertTrue(future.get(5, TimeUnit.SECONDS));
            assertFalse(channel.isOpen());
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(actor.tryClaimCleanRetirement(actor.address()));
            lease.close();
        }
    }
}
