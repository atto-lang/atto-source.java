package dev.oreslang.runtime;

import java.io.DataInputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.security.KeyPair;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantBrokerPipeTest {
    enum Mode { DISCONNECT, WITHDRAW, EXPIRE, BAD_KEY, STALL, CLOSE }

    private static void exercise(Mode mode) throws Exception {
        KeyPair key = TenantGrantTest.key();
        var up = Pipe.open();
        var down = Pipe.open();
        try (var fromHost = up.source(); var toHost = down.sink();
             var fromBroker = down.source(); var toBroker = up.sink();
             var vm = OresVM.create(Runnable::run)) {
            vm.startup();
            long lifetime = TimeUnit.SECONDS.toNanos(mode == Mode.EXPIRE || mode == Mode.STALL ? 2 : 30);
            var release = new java.util.concurrent.CountDownLatch(1);
            var broker = new FutureTask<Void>(() -> {
                try (fromHost; toHost) {
                    var input = new DataInputStream(Channels.newInputStream(fromHost));
                    int length = input.readInt();
                    assertTrue(length > 0 && length < 16384);
                    byte[] request = new byte[length];
                    input.readFully(request);
                    if (mode != Mode.STALL) {
                        var output = Channels.newOutputStream(toHost);
                        byte[] signature = TenantGrantTest.sign(
                                mode == Mode.BAD_KEY ? TenantGrantTest.key() : key, request);
                        output.write(signature, 0, 17);
                        output.write(signature, 17, 47);
                        if (mode == Mode.BAD_KEY) return null;
                        if (mode == Mode.DISCONNECT || mode == Mode.WITHDRAW) {
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                            if (mode == Mode.DISCONNECT) return null;
                            output.write(1);
                        }
                    }
                    assertEquals(-1, input.read());
                }
                return null;
            });
            Thread.startVirtualThread(broker);
            try (var session = TenantBrokerSession.start(vm, key.getPublic(),
                    TenantGrantTest.binding(), lifetime, IsolatePolicy.developer(),
                    ActorRuntime.DispatcherConfig.defaults(), ActorRuntime.TurnExecutor.direct(),
                    (client, watch, challenge, policy, config, turn) -> {
                        try (fromBroker; toBroker) {
                            fromBroker.configureBlocking(false);
                            toBroker.configureBlocking(false);
                            client.exchange(fromBroker.register(watch, 0), toBroker.register(watch, 0),
                                    challenge, policy, config, turn);
                        }
                    })) {
                if (mode == Mode.BAD_KEY || mode == Mode.STALL) {
                    assertThrows(SecurityException.class, () -> session.awaitAdmission(10, TimeUnit.SECONDS));
                } else {
                    session.awaitAdmission(10, TimeUnit.SECONDS);
                    if (mode == Mode.CLOSE) session.close();
                    release.countDown();
                }
                session.awaitDrain(10, TimeUnit.SECONDS);
                assertTrue(!vm.started());
                assertThrows(SecurityException.class, () -> session.awaitAdmission(1, TimeUnit.SECONDS));
                broker.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }

        }
    }

    @Test void disconnect() throws Exception { exercise(Mode.DISCONNECT); }
    @Test void withdrawal() throws Exception { exercise(Mode.WITHDRAW); }
    @Test void expiresWhileIdle() throws Exception { exercise(Mode.EXPIRE); }
    @Test void wrongSigner() throws Exception { exercise(Mode.BAD_KEY); }
    @Test void stalledResponse() throws Exception { exercise(Mode.STALL); }
    @Test void hostClose() throws Exception { exercise(Mode.CLOSE); }
}
