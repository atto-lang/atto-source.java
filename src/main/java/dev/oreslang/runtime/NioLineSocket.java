package dev.oreslang.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Guest line protocol on the VM completion group. One operation per direction. */
public final class NioLineSocket {
    private static final int MAX_BYTES = 1 << 20;
    private final OresContext context;
    private final String endpoint;
    // The numeric address, known once the name has been looked up.
    private volatile String selected;
    private final AsynchronousSocketChannel channel;
    // Keep one revoker for the channel, including gaps between operations.
    // Only the individual completion handlers can settle physical TCP loans.
    private final OresFuture<Void> lifetime = new OresFuture<>(this::retireFromActor);
    private final AtomicBoolean reading = new AtomicBoolean();
    private final AtomicBoolean writing = new AtomicBoolean();
    // Only the current reader owns the unread tail, including across completions.
    private final ByteBuffer input = ByteBuffer.allocate(8192).limit(0);
    private boolean skipLf;

    private NioLineSocket(OresContext context, String endpoint, String selected) throws IOException {
        this.context = context;
        this.endpoint = endpoint;
        this.selected = selected;
        channel = AsynchronousSocketChannel.open(context.vm().nioCompletionGroup());
    }

    static OresFuture<NioLineSocket> connect(OresContext context, String endpoint,
                                            String selected, InetSocketAddress address) {
        return open(context, endpoint, selected, OresFuture.completed(address));
    }

    /** Looks the name up on a data I/O worker. The connection itself still uses the completion group. */
    static OresFuture<NioLineSocket> connectByName(OresContext context, String endpoint,
                                                  Callable<InetSocketAddress> lookup) {
        return open(context, endpoint, null, context.nativeIo().submit("network.connect.resolve", lookup));
    }

    private static OresFuture<NioLineSocket> open(OresContext context, String endpoint,
                                                 String selected, OresFuture<InetSocketAddress> address) {
        final NioLineSocket socket;
        try {
            socket = new NioLineSocket(context, endpoint, selected);
        } catch (IOException failure) {
            return OresFuture.failed(failure);
        }
        try {
            context.nativeIo().register(socket.channel);
            context.actors().ownCurrentActorFuture(socket.lifetime);
            return socket.startConnect(address);
        } catch (Exception failure) {
            socket.revoke();
            return OresFuture.failed(failure);
        }
    }

    private OresFuture<NioLineSocket> startConnect(OresFuture<InetSocketAddress> address) {
        var result = new OresFuture<NioLineSocket>(this::revoke);
        Runnable release = context.nativeIo().borrowTcp(channel);
        final OresFuture<Void> deadline;
        try {
            deadline = context.guestTimers().afterNanos(TimeUnit.SECONDS.toNanos(15));
        } catch (RuntimeException failure) {
            release.run();
            throw failure;
        }
        // A deadline revokes the channel. Only the connect completion can
        // release the native loan, even if cancellation already won.
        deadline.whenCompleteRuntime((ignored, error) -> {
            if (!deadline.isCancelled() && result.failFromRuntime(
                    error == null ? new SocketTimeoutException("TCP connect timed out") : error)) revoke();
        });
        CompletionHandler<Void, Void> handler = new CompletionHandler<>() {
            @Override public void completed(Void ignored, Void attachment) {
                deadline.cancel(false);
                if (!channel.isOpen()) {
                    result.failFromRuntime(new IOException("TCP connect retired"));
                    revoke();
                } else if (!result.completeFromRuntime(NioLineSocket.this)) {
                    revoke();
                }
                result.whenNotificationsDrainedRuntime(release);
            }

            @Override public void failed(Throwable failure, Void attachment) {
                deadline.cancel(false);
                revoke();
                result.failFromRuntime(failure);
                result.whenNotificationsDrainedRuntime(release);
            }
        };
        // The loan and the deadline above already cover the wait for a lookup.
        address.whenCompleteRuntime((destination, failure) -> {
            if (failure != null) {
                handler.failed(failure, null);
                return;
            }
            try {
                selected = NativeIo.numericTcpEndpoint(destination.getAddress(), destination.getPort());
                channel.connect(destination, null, handler);
            } catch (RuntimeException refused) {
                handler.failed(refused, null);
            }
        });
        return result;
    }

    private void requirePermission(String operation) {
        TrustedNetworkIngressGuard.rejectUntrustedDirectNetwork(operation);
        context.requirePermission(RuntimePermissions.Permission.NET, endpoint, operation);
        context.requirePermission(RuntimePermissions.Permission.NET, selected, operation + ".selected");
    }

    private abstract class Transfer<T> implements CompletionHandler<Integer, Void> {
        final OresFuture<T> result = new OresFuture<>(NioLineSocket.this::revoke);
        final AtomicBoolean busy;
        private Runnable release;

        Transfer(AtomicBoolean busy) { this.busy = busy; }

        final OresFuture<T> start() {
            if (!busy.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException("concurrent TCP operation in one direction"));
            }
            try {
                release = context.nativeIo().borrowTcp(channel);
            } catch (RuntimeException failure) {
                busy.set(false);
                return OresFuture.failed(failure);
            }
            completed(0, null);
            return result;
        }

        abstract void progress(int count) throws IOException;

        @Override public final void completed(Integer count, Void ignored) {
            try {
                if (!channel.isOpen()) throw new IOException("TCP socket retired");
                progress(count);
            } catch (IOException | RuntimeException failure) {
                failed(failure, null);
            }
        }

        final void finish(T value) {
            busy.set(false);
            result.completeFromRuntime(value);
            result.whenNotificationsDrainedRuntime(release);
        }

        @Override public final void failed(Throwable failure, Void ignored) {
            revoke();
            busy.set(false);
            result.failFromRuntime(failure);
            result.whenNotificationsDrainedRuntime(release);
        }
    }

    /** The host mapper wraps a nullable line in the evaluator's Option type. */
    public <T> OresFuture<T> readLine(Function<String, T> option) {
        requirePermission("network.socket.read_line");
        return new Transfer<T>(reading) {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            private boolean issued;

            @Override void progress(int count) throws IOException {
                if (issued) input.flip();
                while (input.hasRemaining()) {
                    byte b = input.get();
                    if (skipLf) {
                        skipLf = false;
                        if (b == '\n') continue;
                    }
                    if (b == '\r' || b == '\n') {
                        skipLf = b == '\r';
                        finish(option.apply(line.toString(StandardCharsets.UTF_8)));
                        return;
                    }
                    if (line.size() == MAX_BYTES) throw new IOException("TCP line exceeds 1 MiB");
                    line.write(b);
                }
                if (count < 0) {
                    finish(option.apply(line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8)));
                    return;
                }
                issued = true;
                channel.read(input.clear(), null, this);
            }
        }.start();
    }

    public OresFuture<Void> writeText(String text) {
        requirePermission("network.socket.write_text");
        if (text.length() > MAX_BYTES) return oversizedWrite();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) return oversizedWrite();
        return new Transfer<Void>(writing) {
            private final ByteBuffer buffer = ByteBuffer.wrap(bytes);

            @Override void progress(int count) throws IOException {
                if (count < 0) throw new IOException("TCP peer closed during write");
                if (buffer.hasRemaining()) channel.write(buffer, null, this);
                else finish(null);
            }
        }.start();
    }

    private static OresFuture<Void> oversizedWrite() {
        return OresFuture.failed(new IllegalArgumentException("TCP write exceeds 1 MiB"));
    }

    public OresFuture<Void> closeAsync() {
        context.requireCapability(IsolatePolicy.Capability.NETWORK, "socket.close");
        try {
            closeChannel();
            return OresFuture.completed(null);
        } catch (IOException failure) {
            return OresFuture.failed(failure);
        }
    }

    private void revoke() {
        try { closeChannel(); }
        catch (IOException ignored) { /* A still-open channel stays registered for shutdown. */ }
    }

    private void retireFromActor() {
        try { closeChannel(); }
        catch (IOException failure) {
            // A failed actor-owned revoker must quarantine retirement.
            throw new IllegalStateException("actor TCP close failed", failure);
        }
    }

    private void closeChannel() throws IOException {
        try { channel.close(); }
        finally {
            if (!channel.isOpen()) {
                context.nativeIo().unregister(channel);
                lifetime.completeFromRuntime(null);
            }
        }
    }
}
