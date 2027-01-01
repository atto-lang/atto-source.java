package dev.oreslang.runtime;

import java.io.DataInputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantBrokerSessionTest {
    @Test void unixSocketDisconnectTriggersDrain() throws Exception {
        var key = TenantGrantTest.key();
        UnixDomainSocketAddress address = null;
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
             var vm = OresVM.create(Runnable::run)) {
            listener.bind(null);
            address = (UnixDomainSocketAddress) listener.getLocalAddress();
            vm.startup();
            var release = new java.util.concurrent.CountDownLatch(1);
            var broker = new FutureTask<Void>(() -> {
                try (var peer = listener.accept()) {
                    var input = new DataInputStream(Channels.newInputStream(peer));
                    int length = input.readInt();
                    assertTrue(length > 0 && length < 16384);
                    byte[] request = new byte[length];
                    input.readFully(request);
                    Channels.newOutputStream(peer).write(TenantGrantTest.sign(key, request));
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                }
                return null;
            });
            Thread.startVirtualThread(broker);
            try (var session = TenantBrokerSession.open(vm, address.getPath(), key.getPublic(),
                    TenantGrantTest.binding(), TimeUnit.SECONDS.toNanos(30), IsolatePolicy.developer(),
                    ActorRuntime.DispatcherConfig.defaults(), ActorRuntime.TurnExecutor.direct())) {
                session.awaitAdmission(10, TimeUnit.SECONDS);
                release.countDown();
                session.awaitDrain(10, TimeUnit.SECONDS);
                assertTrue(!vm.started());
                broker.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        } finally {
            if (address != null) java.nio.file.Files.deleteIfExists(address.getPath());
        }
    }
}
