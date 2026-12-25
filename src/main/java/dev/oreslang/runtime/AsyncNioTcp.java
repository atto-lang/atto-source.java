package dev.oreslang.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.CompletionHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Nonblocking TCP for Atto guest Future/await. The VM can drive the socket
 * operations on a carrier-owned selector or a JDK NIO2 group.
 *
 * This narrow v1 exposes numeric loopback-only, raw byte vectors (0..255),
 * bounded reads/writes, a single outstanding accept/read/write per direction,
 * and context-owned resource retirement. No unauthenticated remote access.
 */
public final class AsyncNioTcp {
    private static final int MAX_BYTES = 1024 * 1024;
    // Reads have NO implicit timeout: idle connections are legitimate (an idle
    // subscriber, a pooled client). Idle/heartbeat timeouts are application
    // policy (process.sleep_async + Future.race; cancelling a read closes the
    // socket). Writes keep a deadline so a peer that stops reading is a slow
    // consumer that fails instead of pinning buffers forever (nats-server
    // uses the same 10 s default write_deadline).
    static final int WRITE_TIMEOUT_SECONDS = 10;
    private AsyncNioTcp() { }

    public static OresFuture<Listener> listenAsync(
            OresContext context, String host, int port) {
        Objects.requireNonNull(context);
        if (!"127.0.0.1".equals(host) || port < 1 || port > 65535) {
            throw new SecurityException("Atto async TCP permits numeric IPv4 loopback only");
        }
        context.requirePermission(RuntimePermissions.Permission.NET,
                host + ":" + port, "network.listen_async");
        try {
            InetSocketAddress address = new InetSocketAddress(
                    InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port);
            TcpListener channel = context.vm().nioReadiness().shared()
                    ? ReactorTcp.listen(context.vm().nioReadiness(), address)
                    : listenNio2(context.vm(), address);
            try {
                Listener listener = new Listener(context, channel);
                context.nativeIo().register(listener);
                return OresFuture.completed(listener);
            } catch (Exception failure) {
                channel.close();
                throw failure;
            }
        } catch (Exception failure) {
            return OresFuture.failed(failure);
        }
    }

    interface TcpListener extends AutoCloseable {
        int port() throws IOException;
        void accept(CompletionHandler<TcpSocket, Void> handler);
        @Override void close() throws IOException;
    }

    interface TcpSocket extends AutoCloseable {
        void read(ByteBuffer buffer, CompletionHandler<Integer, Void> handler);
        void write(ByteBuffer buffer, CompletionHandler<Integer, Void> handler);
        void shutdownInput() throws IOException;
        void shutdownOutput() throws IOException;
        @Override void close() throws IOException;
    }

    private static TcpListener listenNio2(OresVM vm, InetSocketAddress address) throws IOException {
        AsynchronousServerSocketChannel server =
                AsynchronousServerSocketChannel.open(vm.nioCompletionGroup());
        try {
            return new Nio2Listener(server.bind(address, 32));
        } catch (IOException | RuntimeException failure) {
            try {
                server.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private record Nio2Listener(AsynchronousServerSocketChannel server) implements TcpListener {
        @Override public int port() throws IOException {
            return ((InetSocketAddress) server.getLocalAddress()).getPort();
        }

        @Override public void accept(CompletionHandler<TcpSocket, Void> handler) {
            server.accept(null, new CompletionHandler<AsynchronousSocketChannel, Void>() {
                @Override public void completed(AsynchronousSocketChannel socket, Void ignored) {
                    try {
                        socket.setOption(StandardSocketOptions.TCP_NODELAY, true);
                    } catch (IOException | RuntimeException failure) {
                        try {
                            socket.close();
                        } catch (IOException closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                        handler.failed(failure, null);
                        return;
                    }
                    handler.completed(new Nio2Socket(socket), null);
                }
                @Override public void failed(Throwable failure, Void ignored) {
                    handler.failed(failure, null);
                }
            });
        }

        @Override public void close() throws IOException {
            server.close();
        }
    }

    private record Nio2Socket(AsynchronousSocketChannel socket) implements TcpSocket {
        @Override public void read(ByteBuffer buffer, CompletionHandler<Integer, Void> handler) {
            socket.read(buffer, null, handler);
        }

        @Override public void write(ByteBuffer buffer, CompletionHandler<Integer, Void> handler) {
            socket.write(buffer, WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS, null, handler);
        }

        @Override public void shutdownInput() throws IOException { socket.shutdownInput(); }
        @Override public void shutdownOutput() throws IOException { socket.shutdownOutput(); }
        @Override public void close() throws IOException { socket.close(); }
    }

    public static final class Listener implements AutoCloseable {
        private final OresContext context;
        private final TcpListener channel;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean accepting = new AtomicBoolean();

        private Listener(OresContext context, TcpListener channel) {
            this.context = context;
            this.channel = channel;
        }

        public int port() {
            try {
                return channel.port();
            } catch (IOException failure) {
                throw new IllegalStateException("listener closed", failure);
            }
        }

        /**
         * Host cancellation closes the listener, since a posted NIO2
         * completion-handler accept cannot be withdrawn independently.
         * Guest code revokes the pending accept through listener.close_async().
         */
        public OresFuture<Connection> acceptAsync() {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "listener.accept_async");
            if (closed.get() || !accepting.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException(
                        "closed listener or simultaneous accept"));
            }
            final ActorSocketLifetime lifetime;
            try {
                if (ActorRuntime.inActorExecution()) {
                    var runtime = context.actors();
                    var receipt = runtime.enrollCurrentNativePhysicalOperation();
                    if (receipt == null) throw new IllegalStateException("actor TCP accept sealed");
                    lifetime = new ActorSocketLifetime(this, runtime, receipt);
                } else {
                    lifetime = null;
                }
            } catch (RuntimeException denied) {
                accepting.set(false);
                return OresFuture.failed(denied);
            }
            return OresFuture.fromCallback(callback -> {
                try {
                    channel.accept(new CompletionHandler<TcpSocket, Void>() {
                        @Override public void completed(
                                TcpSocket accepted, Void ignored) {
                            accepting.set(false);
                            var connection = new Connection(context, accepted, lifetime);
                            try {
                                if (closed.get()) {
                                    throw new IOException("listener retired during accept");
                                }
                                context.nativeIo().register(connection);
                                if (lifetime != null && !lifetime.attach(connection)) {
                                    connection.close();
                                    if (!callback.isDone())
                                        callback.reject(new IOException("owner retired during accept"));
                                } else if (!callback.tryResolve(connection)) {
                                    connection.close();
                                }
                            } catch (Exception failure) {
                                connection.closeQuietly();
                                if (!callback.isDone()) callback.reject(failure);
                            }
                        }
                        @Override public void failed(Throwable failure, Void ignored) {
                            accepting.set(false);
                            if (lifetime != null) lifetime.settle(null);
                            callback.reject(failure);
                        }
                    });
                } catch (RuntimeException failure) {
                    accepting.set(false);
                    if (lifetime != null) lifetime.settle(null);
                    if (!callback.isDone()) callback.reject(failure);
                }
            }, () -> {
                try { close(); } catch (IOException ignored) { }
            });
        }

        public OresFuture<Void> closeAsync() {
            try {
                close();
                return OresFuture.completed(null);
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            }
        }

        @Override public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) return;
            context.nativeIo().unregister(this);
            channel.close();
        }
    }

    /**
     * The actor that accepts this connection owns its descriptor independently
     * of each read or write. An accept completing after STOP closes its result
     * before settling the exact physical receipt.
     */
    private static final class ActorSocketLifetime {
        private final Listener listener;
        private final Consumer<Throwable> physicalReceipt;
        private final OresFuture<Void> revocation = new OresFuture<>(this::revoke);
        private Connection connection;
        private boolean revoked;
        private boolean settled;

        ActorSocketLifetime(Listener listener, ActorRuntime runtime,
                Consumer<Throwable> physicalReceipt) {
            this.listener = listener;
            this.physicalReceipt = physicalReceipt;
            runtime.ownCurrentActorFuture(revocation);
        }

        synchronized boolean attach(Connection accepted) {
            if (revoked || settled) return false;
            connection = accepted;
            return true;
        }

        private void revoke() {
            Connection accepted;
            synchronized (this) {
                if (settled) return;
                revoked = true;
                accepted = connection;
            }
            try {
                if (accepted == null) listener.close();
                else accepted.close();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        void settle(Throwable failure) {
            synchronized (this) {
                if (settled) return;
                settled = true;
                connection = null;
            }
            try {
                physicalReceipt.accept(failure);
            } finally {
                revocation.completeFromRuntime(null);
            }
        }
    }

    public static final class Connection implements AutoCloseable {
        private final OresContext context;
        private final TcpSocket channel;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean reading = new AtomicBoolean();
        private final AtomicBoolean writing = new AtomicBoolean();
        // Raw-byte and RESP2 reads are mutually exclusive for each physical socket.
        private final AtomicInteger readerMode = new AtomicInteger();
        private ByteBuffer respInput = ByteBuffer.allocate(4096);
        private final ActorSocketLifetime lifetime;

        Connection(OresContext context, TcpSocket channel) {
            this(context, channel, null);
        }

        private Connection(OresContext context, TcpSocket channel, ActorSocketLifetime lifetime) {
            this.context = context;
            this.channel = channel;
            this.lifetime = lifetime;
        }

        /**
         * Binary NIO read directly into a bounded byte array, exposing exactly
         * one owning, immutable Bytes handle. Clean EOF returns empty Bytes;
         * zero-byte kernel completions rearm until nonzero bytes or EOF.
         */
        public OresFuture<OresBytes> readOwnedBytesAsync(int maxBytes) {
            return readRawAsync(maxBytes, "socket.read_owned_bytes_async", (storage, count) ->
                    OresBytes.fromDetached(count == storage.length
                            ? storage : java.util.Arrays.copyOf(storage, count)),
                    OresBytes::close);
        }

        /**
         * The kernel write owns the transferred bytes through its physical
         * completion. Future cancellation requests channel close and leaves
         * the bytes and actor I/O loan with the transport callback.
         */
        public OresFuture<Void> writeOwnedBytesAsync(OresBytes owned) {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "socket.write_owned_bytes_async");
            Objects.requireNonNull(owned, "owned Bytes");
            if (closed.get() || !writing.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException("closed socket or concurrent owned write"));
            }
            // Function admission consumes a linear Bytes argument.  Mirror
            // that static ownership transfer in the runtime before kernel IO.
            final AsyncNativeIo.IoLoan actorLoan;
            try {
                actorLoan = borrowActorSocket();
            } catch (RuntimeException failure) {
                writing.set(false);
                return OresFuture.failed(failure);
            }
            final OresBytes transferred;
            try {
                transferred = owned.take();
            } catch (RuntimeException failure) {
                writing.set(false);
                if (actorLoan != null) actorLoan.close();
                return OresFuture.failed(failure);
            }
            OresBytes.ReadLease lease = transferred.readLease();
            ByteBuffer buffer = lease.buffer();
            OresFuture<Void> future = OresFuture.fromCallback(callback -> {
                class OwnedWrite implements CompletionHandler<Integer, Void> {
                    void submit() {
                        try {
                            channel.write(buffer, this);
                        } catch (RuntimeException failure) {
                            finish(failure);
                        }
                    }

                    @Override public void completed(Integer count, Void ignored) {
                        if (closed.get() || count == null || count < 0) {
                            finish(new IOException("socket retired during owned write"));
                        } else if (buffer.hasRemaining()) {
                            submit();
                        } else {
                            finish(null);
                        }
                    }
                    @Override public void failed(Throwable failure, Void ignored) {
                        finish(failure);
                    }

                    void finish(Throwable failure) {
                        writing.set(false);
                        try (actorLoan) {
                            lease.close();
                            transferred.close();
                            if (failure == null) callback.resolve(null);
                            else callback.reject(failure);
                        }
                    }
                }
                var write = new OwnedWrite();
                if (buffer.hasRemaining()) write.submit();
                else write.finish(null);
            }, this::closeQuietly);
            return context.actors().ownCurrentActorFuture(future);
        }

        public OresFuture<List<Integer>> readBytesAsync(int maxBytes) {
            return readRawAsync(maxBytes, "socket.read_bytes_async", (storage, count) -> {
                if (count == 0) return List.of();
                ArrayList<Integer> bytes = new ArrayList<>(count);
                for (int i = 0; i < count; i++) bytes.add(storage[i] & 0xff);
                return List.copyOf(bytes);
            }, ignored -> { });
        }

        private AsyncNativeIo.IoLoan borrowActorSocket() {
            return ActorRuntime.inActorExecution() ? context.nativeIo().borrow(this) : null;
        }

        private <T> OresFuture<T> readRawAsync(int maxBytes, String operation,
                BiFunction<byte[], Integer, T> decode, Consumer<T> discard) {
            context.requireCapability(IsolatePolicy.Capability.NETWORK, operation);
            if (!readerMode.compareAndSet(0, 1) && readerMode.get() != 1) {
                throw new IllegalStateException("cannot mix raw reads and RESP2 framed reads");
            }
            if (maxBytes < 1 || maxBytes > MAX_BYTES) {
                throw new IllegalArgumentException("read bytes must be 1..1048576");
            }
            if (closed.get() || !reading.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException(
                        "closed socket or concurrent read"));
            }
            byte[] storage = new byte[maxBytes];
            ByteBuffer buffer = ByteBuffer.wrap(storage);
            final AsyncNativeIo.IoLoan actorLoan;
            try {
                actorLoan = borrowActorSocket();
            } catch (RuntimeException failure) {
                reading.set(false);
                return OresFuture.failed(failure);
            }
            OresFuture<T> future = OresFuture.fromCallback(callback -> {
                class RawRead implements CompletionHandler<Integer, Void> {
                    void submit() {
                        try {
                            channel.read(buffer, this);
                        } catch (RuntimeException failure) {
                            failed(failure, null);
                        }
                    }

                    @Override public void completed(Integer count, Void ignored) {
                        if (closed.get()) {
                            failed(new IOException("socket retired during read"), null);
                        } else if (count != null && count == 0) {
                            submit(); // Zero bytes do not mean EOF.
                        } else {
                            reading.set(false);
                            try (actorLoan) {
                                T value = decode.apply(storage,
                                        count == null || count < 0 ? Integer.valueOf(0) : count);
                                if (!callback.tryResolve(value)) discard.accept(value);
                            }
                        }
                    }

                    @Override public void failed(Throwable failure, Void ignored) {
                        reading.set(false);
                        try (actorLoan) {
                            callback.reject(failure);
                        }
                    }
                }
                new RawRead().submit();
            }, this::closeQuietly);
            return context.actors().ownCurrentActorFuture(future);
        }

        /**
         * Async RESP2 frame reader, returning ["OP", "hex-key", "hex-value"].
         * This codec is transport-only: the Atto actor still owns the map.
         * A zero-length list means clean EOF. Incomplete EOF fails closed.
         */
        public OresFuture<List<String>> readResp2HexAsync() {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "socket.read_resp2_hex_async");
            if (!readerMode.compareAndSet(0, 2) && readerMode.get() != 2) {
                throw new IllegalStateException("cannot mix framed RESP2 and raw socket reads");
            }
            if (closed.get() || !reading.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException(
                        "closed socket or concurrent RESP2 reader"));
            }
            return OresFuture.fromCallback(this::continueRespRead, this::closeQuietly);
        }

        private void continueRespRead(OresFuture.Callback<List<String>> callback) {
            if (closed.get()) {
                reading.set(false);
                callback.reject(new IOException("socket retired before RESP2 read"));
                return;
            }
            respInput.flip();
            AsyncNioResp2.Parsed frame;
            long parseStarted = CorePerf.start();
            try {
                frame = AsyncNioResp2.parse(respInput);
            } catch (IOException invalid) {
                reading.set(false);
                closeQuietly();
                callback.reject(invalid);
                return;
            } finally {
                CorePerf.end(CorePerf.REDIS_RESP_PARSE, parseStarted);
            }
            if (frame != null) {
                respInput.position(frame.consumed());
                respInput.compact(); // Preserve bytes of pipelined subsequent frames.
                reading.set(false);
                callback.resolve(frame.parts());
                return;
            }
            respInput.compact();
            if (!respInput.hasRemaining()) {
                if (respInput.capacity() >= AsyncNioResp2.MAX_FRAME) {
                    reading.set(false);
                    closeQuietly();
                    callback.reject(new IOException("RESP2 frame buffer limit exceeded"));
                    return;
                }
                ByteBuffer enlarged = ByteBuffer.allocate(Math.min(
                        AsyncNioResp2.MAX_FRAME, respInput.capacity() * 2));
                respInput.flip();
                enlarged.put(respInput);
                respInput = enlarged;
            }
            try {
                channel.read(respInput,
                        new CompletionHandler<Integer, Void>() {
                    @Override public void completed(Integer count, Void ignored) {
                        if (count == null || count < 0) {
                            int buffered = respInput.position();
                            reading.set(false);
                            if (buffered != 0) {
                                closeQuietly();
                                callback.reject(new IOException("truncated RESP2 frame on EOF"));
                            } else {
                                callback.resolve(List.of());
                            }
                            return;
                        }
                        // A zero-byte completion is not EOF, retry without
                        // reentrant guest code or actor scheduler blocking.
                        continueRespRead(callback);
                    }
                    @Override public void failed(Throwable failure, Void ignored) {
                        reading.set(false);
                        closeQuietly();
                        callback.reject(failure);
                    }
                });
            } catch (RuntimeException failure) {
                reading.set(false);
                closeQuietly();
                callback.reject(failure);
            }
        }

        /**
         * Encode one bounded actor reply and write through the same NIO2
         * CompletionHandler. One guest actor output per GET, no blocking IO.
         */
        public OresFuture<Void> writeResp2ReplyAsync(String reply) {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "socket.write_resp2_reply_async");
            try {
                return writeDetachedAsync(AsyncNioResp2.encodeCompositeReply(reply));
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            }
        }

        public OresFuture<Void> writeResp2HexAsync(String status, String hexPayload) {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "socket.write_resp2_hex_async");
            // Keep the serializer CPU interval distinct from submitting the
            // asynchronous write. The two may overlap only in observer reports,
            // never in measurement windows for this request.
            long encodeStarted = CorePerf.start();
            byte[] frame;
            try {
                frame = AsyncNioResp2.encode(status, hexPayload);
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            } finally {
                CorePerf.end(CorePerf.REDIS_RESP_ENCODE, encodeStarted);
            }
            long submitStarted = CorePerf.start();
            try {
                return writeDetachedAsync(frame);
            } finally {
                CorePerf.end(CorePerf.REDIS_TCP_WRITE_SUBMIT, submitStarted);
            }
        }

        private void closeQuietly() {
            try { close(); } catch (IOException ignored) { }
        }

        public OresFuture<Void> writeBytesAsync(List<?> input) {
            context.requireCapability(IsolatePolicy.Capability.NETWORK,
                    "socket.write_bytes_async");
            Objects.requireNonNull(input);
            if (input.size() > MAX_BYTES) {
                throw new IllegalArgumentException("write exceeds 1048576 bytes");
            }
            byte[] detached = new byte[input.size()];
            for (int i = 0; i < input.size(); i++) {
                Object value = input.get(i);
                if (!(value instanceof Number n)
                        || n.doubleValue() != n.intValue()
                        || n.intValue() < 0 || n.intValue() > 255) {
                    throw new IllegalArgumentException("write requires byte values 0..255");
                }
                detached[i] = (byte) ((Number) value).intValue();
            }
            return writeDetachedAsync(detached);
        }

        private OresFuture<Void> writeDetachedAsync(byte[] detached) {
            if (closed.get() || !writing.compareAndSet(false, true)) {
                return OresFuture.failed(new IllegalStateException(
                        "closed socket or concurrent write"));
            }
            ByteBuffer buffer = ByteBuffer.wrap(detached);
            // Includes async kernel completion latency, not just write CPU time.
            long writeStarted = CorePerf.start();
            return OresFuture.fromCallback(callback -> {
                CompletionHandler<Integer, Void> handler = new CompletionHandler<>() {
                    @Override public void completed(Integer count, Void ignored) {
                        if (closed.get() || count == null || count < 0) {
                            writing.set(false);
                            callback.reject(new IOException("socket closed during write"));
                            return;
                        }
                        if (buffer.hasRemaining()) {
                            try {
                                channel.write(buffer, this);
                            } catch (RuntimeException failure) {
                                writing.set(false);
                                callback.reject(failure);
                            }
                        } else {
                            writing.set(false);
                            CorePerf.end(CorePerf.REDIS_TCP_WRITE, writeStarted);
                            callback.resolve(null);
                        }
                    }
                    @Override public void failed(Throwable failure, Void ignored) {
                        writing.set(false);
                        callback.reject(failure);
                    }
                };
                try {
                    if (!buffer.hasRemaining()) {
                        writing.set(false);
                        callback.resolve(null);
                    } else {
                        channel.write(buffer, handler);
                    }
                } catch (RuntimeException failure) {
                    writing.set(false);
                    callback.reject(failure);
                }
            }, this::closeQuietly);
        }

        public OresFuture<Void> closeAsync() {
            try {
                close();
                return OresFuture.completed(null);
            } catch (IOException failure) {
                return OresFuture.failed(failure);
            }
        }

        // ---- split halves (spec chapter 26, Async TCP v1.1) ----------------
        private final AtomicBoolean split = new AtomicBoolean();
        private final AtomicInteger liveHalves = new AtomicInteger();

        /**
         * Consume this connection into an independently owned read half and
         * write half. The socket already admits one pending read and one
         * pending write at a time, so two tasks may each own one direction.
         * The socket closes once both halves are closed.
         */
        public Halves split() {
            if (closed.get() || !split.compareAndSet(false, true)) {
                throw new IllegalStateException("closed or already split NioConnection");
            }
            liveHalves.set(2);
            return new Halves(new ReadHalf(this), new WriteHalf(this));
        }

        private void releaseHalf(boolean readSide) {
            try {
                if (readSide) channel.shutdownInput(); else channel.shutdownOutput();
            } catch (IOException | RuntimeException ignored) {
                // The peer may already be gone; the full close below still runs.
            }
            if (liveHalves.decrementAndGet() == 0) closeQuietly();
        }

        @Override public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) return;
            Throwable closeFailure = null;
            try {
                context.nativeIo().unregister(this);
                channel.close();
            } catch (IOException | RuntimeException | Error failure) {
                closeFailure = failure;
                throw failure;
            } finally {
                if (lifetime != null) lifetime.settle(closeFailure);
            }
        }
    }

    /** Result of {@link Connection#split()}: guest value Tuple[NioReader, NioWriter]. */
    public record Halves(ReadHalf reader, WriteHalf writer) { }

    /** Read direction of a split connection; affine Send, never shared. */
    public static final class ReadHalf {
        private final Connection connection;
        private final AtomicBoolean released = new AtomicBoolean();
        private ReadHalf(Connection connection) { this.connection = connection; }

        private void requireLive() {
            if (released.get()) throw new IllegalStateException("closed NioReader");
        }
        public OresFuture<OresBytes> readOwnedBytesAsync(int maxBytes) {
            requireLive();
            return connection.readOwnedBytesAsync(maxBytes);
        }
        public OresFuture<List<Integer>> readBytesAsync(int maxBytes) {
            requireLive();
            return connection.readBytesAsync(maxBytes);
        }
        public OresFuture<Void> closeAsync() {
            if (released.compareAndSet(false, true)) connection.releaseHalf(true);
            return OresFuture.completed(null);
        }
    }

    /** Write direction of a split connection; affine Send, never shared. */
    public static final class WriteHalf {
        private final Connection connection;
        private final AtomicBoolean released = new AtomicBoolean();
        private WriteHalf(Connection connection) { this.connection = connection; }

        private void requireLive() {
            if (released.get()) throw new IllegalStateException("closed NioWriter");
        }
        public OresFuture<Void> writeOwnedBytesAsync(OresBytes bytes) {
            requireLive();
            return connection.writeOwnedBytesAsync(bytes);
        }
        public OresFuture<Void> writeBytesAsync(List<?> bytes) {
            requireLive();
            return connection.writeBytesAsync(bytes);
        }
        public OresFuture<Void> closeAsync() {
            if (released.compareAndSet(false, true)) connection.releaseHalf(false);
            return OresFuture.completed(null);
        }
    }
}
