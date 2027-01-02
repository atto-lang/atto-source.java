package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

final class MixedCarrierProgressTest {
    @Test @Timeout(45)
    void realLoopbackAndControlProgressWhileEverySharedActorCarrierIsBusy() throws Exception {
        for (int n : new int[]{1, 2, 4}) {
            var release = new AtomicBoolean();
            var entered = new CountDownLatch(n);
            var exited = new CountDownLatch(n);
            Set<Thread> threads = ConcurrentHashMap.newKeySet();
            var updates = new AtomicLong();
            try (OresVM vm = OresVM.createConfigured(Runnable::run, null, "2");
                 ServerSocketChannel server = ServerSocketChannel.open()) {
                var runtime = vm.createActorRuntime(IsolatePolicy.developer(),
                    new ActorRuntime.DispatcherConfig(n, n, 8, 64), ActorRuntime.TurnExecutor.direct());
                server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                try (SocketChannel writer = SocketChannel.open(server.getLocalAddress());
                     SocketChannel reader = server.accept()) {
                    try {
                        var actors = new java.util.ArrayList<ActorRuntime.ActorRef<Integer>>();
                        for (int i=0; i<n; i++) {
                            var actor = runtime.<Integer>spawnShared(() -> (message, context) -> {
                                threads.add(Thread.currentThread());
                                entered.countDown();
                                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                try {
                                    while (!release.get() && System.nanoTime() < limit) {
                                        updates.incrementAndGet();
                                        Thread.onSpinWait();
                                    }
                                } finally { exited.countDown(); }
                            });
                            actors.add(actor);
                            actor.getReady().get(5, TimeUnit.SECONDS);
                        }
                        for (var actor : actors) actor.send(1);
                        assertTrue(entered.await(5, TimeUnit.SECONDS));
                        assertEquals(n, threads.size());
                        long before = updates.get();
                        long max = 0;
                        for (int i=0; i<32; i++) {
                            long start = System.nanoTime();
                            var watch = vm.nioReadiness().watch(reader, SelectionKey.OP_READ);
                            assertEquals(1, writer.write(ByteBuffer.wrap(new byte[]{(byte)i})));
                            assertNotEquals(0, watch.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
                            ByteBuffer one = ByteBuffer.allocate(1);
                            assertEquals(1, reader.read(one));
                            assertEquals((byte)i, one.get(0));
                            vm.executeControl(() -> assertTrue(Thread.currentThread().getName().startsWith("ores-control-plane-")))
                                .get(2, TimeUnit.SECONDS);
                            max = Math.max(max, System.nanoTime()-start);
                            assertEquals(n, exited.getCount(), "actor carriers must remain occupied");
                        }
                        // On a busy machine the rounds above can end before a carrier gets the processor again.
                        long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (updates.get() == before && System.nanoTime() < patience) Thread.sleep(1);
                        assertTrue(updates.get() > before, "actors never went on");
                        assertEquals(n, exited.getCount(), "actor carriers must remain occupied");
                        assertTrue(vm.nioReadiness().awaitIdle(5, TimeUnit.SECONDS));
                        System.out.println("MIXED_HOST_PROGRESS_PASS carriers="+n+" tcp=32 control=32 max_ns="+max);
                    } finally {
                        release.set(true);
                        assertTrue(exited.await(5, TimeUnit.SECONDS));
                    }
                }
            }
        }
    }
}
