package dev.oreslang.runtime;

import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One host-owned grant per local broker connection. The supervisor owns this
 * session and waits for retirement before releasing the VM. Use a protected
 * socket directory. The signed response authenticates the grant, not the peer.
 */
final class TenantBrokerSession implements AutoCloseable {
    private final OresVM vm;
    private final long start = System.nanoTime();
    private final long lifetime;
    private final CountDownLatch admitted = new CountDownLatch(1);
    private final CountDownLatch drained = new CountDownLatch(1);
    private volatile boolean revoked;
    private volatile Selector selector;
    private ActorRuntime runtime;
    private volatile Throwable admissionFailure;
    private Throwable drainFailure;

    private TenantBrokerSession(OresVM vm, long lifetime) {
        this.vm = vm;
        this.lifetime = lifetime;
    }

    interface Transport {
        void exchange(TenantBrokerSession session, Selector watch, byte[] challenge,
                IsolatePolicy policy, ActorRuntime.DispatcherConfig config,
                ActorRuntime.TurnExecutor turn) throws IOException;
    }

    // Called by the host after startup. Only this session may close the VM.
    static TenantBrokerSession open(OresVM vm, Path socket, PublicKey pinned,
            TenantExecutionLease.Binding expected, long lifetimeNanos, IsolatePolicy policy,
            ActorRuntime.DispatcherConfig config, ActorRuntime.TurnExecutor turn) {
        return start(vm, pinned, expected, lifetimeNanos, policy, config, turn,
                (session, watch, request, ceiling, dispatch, executor) -> {
                    try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                        channel.configureBlocking(false);
                        SelectionKey key = channel.register(watch, 0);
                        if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
                            while (!channel.finishConnect()) session.ready(key, SelectionKey.OP_CONNECT);
                        }
                        session.exchange(key, key, request, ceiling, dispatch, executor);
                    }
                });
    }

    static TenantBrokerSession start(OresVM vm, PublicKey pinned,
            TenantExecutionLease.Binding expected, long lifetimeNanos, IsolatePolicy policy,
            ActorRuntime.DispatcherConfig config, ActorRuntime.TurnExecutor turn, Transport transport) {
        var session = new TenantBrokerSession(vm, lifetimeNanos);
        byte[] challenge = vm.beginTenantAdmission(pinned, expected, lifetimeNanos);
        try {
            Thread.ofVirtual().name("tenant-broker").start(() ->
                    session.run(transport, challenge, policy, config, turn));
            return session;
        } catch (RuntimeException | Error failure) {
            vm.revokeTenant();
            throw failure; // Supervisor must close this fenced VM.
        }
    }

    private long remaining() throws IOException {
        long elapsed = System.nanoTime() - start;
        if (revoked || Thread.currentThread().isInterrupted() || elapsed < 0 || elapsed >= lifetime) {
            throw new IOException("tenant broker session expired or revoked");
        }
        return lifetime - elapsed;
    }

    private void ready(SelectionKey key, int op) throws IOException {
        key.interestOps(op);
        while (true) {
            long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining()));
            if (key.selector().select(millis) == 0) continue;
            key.selector().selectedKeys().clear();
            remaining();
            if ((key.readyOps() & op) != 0) return;
        }
    }

    private void run(Transport transport, byte[] challenge, IsolatePolicy policy,
            ActorRuntime.DispatcherConfig config, ActorRuntime.TurnExecutor turn) {
        try (var watch = Selector.open()) {
            selector = watch;
            remaining();
            transport.exchange(this, watch, challenge, policy, config, turn);
        } catch (IOException | RuntimeException failure) {
            admissionFailure = failure;
        } finally {
            close();
            selector = null;
            admitted.countDown();
            try {
                vm.revokeTenantAndDrain();
            } catch (RuntimeException | Error failure) {
                drainFailure = failure;
                throw failure;
            } finally {
                drained.countDown();
            }
        }
    }

    void exchange(SelectionKey read, SelectionKey write, byte[] challenge,
            IsolatePolicy policy, ActorRuntime.DispatcherConfig config, ActorRuntime.TurnExecutor turn)
            throws IOException {
        var input = (java.nio.channels.ReadableByteChannel) read.channel();
        var output = (java.nio.channels.WritableByteChannel) write.channel();
        try {
            var request = ByteBuffer.allocate(4 + challenge.length)
                    .putInt(challenge.length).put(challenge).flip();
            while (request.hasRemaining()) {
                remaining();
                if (output.write(request) == 0) ready(write, SelectionKey.OP_WRITE);
            }
            write.interestOps(0);
            var response = ByteBuffer.allocate(64);
            while (response.hasRemaining()) {
                remaining();
                int n = input.read(response);
                if (n < 0) throw new EOFException("incomplete grant");
                if (n == 0) ready(read, SelectionKey.OP_READ);
            }
            remaining();
            var candidate = vm.completeTenantAdmission(response.array(), policy, config, turn);
            remaining();
            // No further messages are valid. Any byte or EOF revokes the grant.
            var signal = ByteBuffer.allocate(1);
            if (input.read(signal) != 0) throw new IOException("grant withdrawn");
            runtime = candidate;
            admitted.countDown();
            while (input.read(signal) == 0) ready(read, SelectionKey.OP_READ);
        } finally {
            // Fence before transport teardown, even on a read error.
            close();
        }
    }

    // Host-only waits. An admission timeout or interruption cancels the session.
    ActorRuntime awaitAdmission(long timeout, TimeUnit unit) throws InterruptedException, TimeoutException {
        try {
            if (!admitted.await(timeout, unit)) throw new TimeoutException("tenant admission");
        } catch (InterruptedException | TimeoutException failure) {
            close();
            throw failure;
        }
        if (runtime == null || revoked || System.nanoTime() - start >= lifetime) throw new SecurityException("tenant admission denied", admissionFailure);
        return runtime;
    }

    @Override public void close() {
        vm.revokeTenant();
        revoked = true;
        Selector watch = selector;
        if (watch != null) watch.wakeup();
    }

    void awaitDrain(long timeout, TimeUnit unit) throws InterruptedException, TimeoutException {
        if (!drained.await(timeout, unit)) throw new TimeoutException("tenant drain incomplete");
        if (drainFailure != null) throw new IllegalStateException("tenant drain failed", drainFailure);
    }
}
