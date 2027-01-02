package dev.oreslang.runtime;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.InterruptedByTimeoutException;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** One exchange per socket at a time. Socket operations run in bounded
 * control turns. Readiness only publishes work to existing VM carriers. */
final class CarrierHttpServer {
    private static final ThreadLocal<CarrierHttpServer> CURRENT_TRANSPORT = new ThreadLocal<>();
    private final OresVM vm;
    private final NioReadinessGroup ready;
    private final ServerSocketChannel listener;
    private final InetSocketAddress address;
    private final Consumer<HttpExchange> receive;
    private final int capacity, bodyLimit;
    private final boolean proxy;
    private final AtomicLong bodyBytes = new AtomicLong();
    private final long timeout;
    private final Set<Connection> clients = new HashSet<>();
    private final OresFuture<Void> drained = new OresFuture<>();
    private OresFuture<Integer> accepting;
    private OresFuture<Void> deadline;
    private volatile boolean stopped;
    private boolean listenerClosed;
    private boolean forceStopRequested;
    private int transportDebt;
    private boolean transportRetired;
    // Bound even hostile listeners that configure both a large body limit and
    // many sockets. Request bodies are charged as they arrive, so a large limit
    // does not take connection slots from clients that send no large body.
    private static final long MAX_BODY_BYTES = 512L * 1024 * 1024;

    CarrierHttpServer(OresVM vm, InetSocketAddress address, int capacity, int bodyLimit,
                      int millis, Consumer<HttpExchange> receive) throws IOException {
        this(vm, address, capacity, bodyLimit, millis, receive, false);
    }

    CarrierHttpServer(OresVM vm, InetSocketAddress address, int capacity, int bodyLimit,
                      int millis, Consumer<HttpExchange> receive, boolean proxy) throws IOException {
        this.vm = vm;
        this.proxy = proxy;
        ready = vm.nioReadiness();
        this.receive = receive;
        this.capacity = Math.min(65536, Math.max(32, 2 * capacity));
        this.bodyLimit = bodyLimit;
        timeout = TimeUnit.MILLISECONDS.toNanos(millis);
        listener = ServerSocketChannel.open();
        try {
            listener.configureBlocking(false);
            listener.bind(address, capacity);
            this.address = (InetSocketAddress) listener.getLocalAddress();
        } catch (Throwable failure) {
            listener.close();
            throw failure;
        }
    }

    int port() { return address.getPort(); }

    synchronized void start() {
        if (stopped) return;
        keepTransport();
        OresFuture<Integer> interest = ready.watch(listener, SelectionKey.OP_ACCEPT);
        accepting = interest;
        interest.whenCompleteRuntime((op, error) -> {
            try {
                if (stopped) return;
                if (error == null) publish(this::accept, () -> stop(0));
                else stop(0);
            } finally { retireTransport(); }
        });
    }

    /** Every accepted carrier turn and readiness publication owes a receipt.
     * Registration precedes publication; a handoff registers the next debt
     * before releasing its own. Queue discard provides a terminal receipt. */
    private synchronized void keepTransport() { transportDebt++; }

    private void retireTransport() {
        synchronized (this) {
            if (--transportDebt < 0) throw new IllegalStateException("HTTP transport debt underflow");
        }
        checkDrained();
    }

    private void publish(Runnable work, Runnable denied) {
        boolean retired;
        synchronized (this) {
            retired = transportRetired;
            if (!retired) keepTransport();
        }
        if (retired) { denied.run(); return; }
        var turn = new LocalityCarrierPool.TransportTurn() {
            @Override public void run() {
                CarrierHttpServer previous = CURRENT_TRANSPORT.get();
                CURRENT_TRANSPORT.set(CarrierHttpServer.this);
                try { work.run(); }
                finally {
                    // Keep the slot: removing it makes every later turn create it again.
                    CURRENT_TRANSPORT.set(previous);
                    retireTransport();
                }
            }
            @Override public void discard() {
                try { denied.run(); } finally { retireTransport(); }
            }
        };
        try { vm.executeTransport(turn); }
        catch (RejectedExecutionException stopped) { turn.discard(); }
    }

    private void accept() {
        try {
            for (int i = 0; i < 32 && !stopped; i++) {
                SocketChannel channel = listener.accept();
                if (channel == null) break;
                Connection client;
                try {
                    channel.configureBlocking(false);
                    channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                    synchronized (this) {
                        if (stopped || clients.size() >= capacity) {
                            channel.close();
                            continue;
                        }
                        client = new Connection(channel);
                        clients.add(client);
                    }
                } catch (IOException invalid) {
                    channel.close();
                    continue;
                }
                client.read();
            }
            start();
        } catch (IOException failure) {
            if (!stopped) stop(0);
        }
    }

    OresFuture<Void> stop(int graceMillis) {
        synchronized (this) {
            if (stopped) {
                if (graceMillis != 0 || forceStopRequested || listenerClosed && clients.isEmpty()) return drained;
            }
            stopped = true;
            if (graceMillis == 0) forceStopRequested = true;
            keepTransport();
        }
        // The caller or timer only seals admission and publishes cleanup. If
        // the carrier queue is already unavailable, force-close without writes.
        try {
            publish(() -> stopOnCarrier(graceMillis), () -> stopOnCarrier(0));
        } finally { retireTransport(); }
        return drained;
    }

    private void stopOnCarrier(int graceMillis) {
        List<Connection> snapshot;
        synchronized (this) {
            if (!listenerClosed) {
                if (accepting != null) accepting.cancel(false);
                try { listener.close(); } catch (IOException ignored) { }
                listenerClosed = true;
            }
            snapshot = List.copyOf(clients);
            if (graceMillis > 0 && !snapshot.isEmpty() && deadline == null) {
                keepTransport();
                var timer = ready.afterNanos(TimeUnit.MILLISECONDS.toNanos(graceMillis));
                deadline = timer;
                timer.whenCompleteRuntime((ignored, failure) -> {
                    try { if (!timer.isCancelled()) stop(0); }
                    finally { retireTransport(); }
                });
            }
        }
        for (Connection connection : snapshot) {
            if (graceMillis == 0 || !connection.serving) connection.closeOnCarrier();
        }
        checkDrained();
    }

    private void retired(Connection connection) {
        OresFuture<Void> timer;
        synchronized (this) {
            clients.remove(connection);
            timer = stopped && clients.isEmpty() ? deadline : null;
        }
        if (timer != null) timer.cancel(false);
        checkDrained();
    }

    private void checkDrained() {
        boolean last;
        synchronized (this) {
            last = stopped && listenerClosed && clients.isEmpty() && transportDebt == 0;
            if (last) transportRetired = true;
        }
        if (last) drained.completeFromRuntime(null);
    }

    private final class Connection {
        private final SocketChannel channel;
        private final InetSocketAddress remote;
        private final ByteBuffer incoming = ByteBuffer.allocate(8192);
        private Http1Input decoder = newDecoder();
        private int reserved;
        private Runnable closeHook;
        private OresFuture<Integer> watch;
        private volatile long expires = System.nanoTime() + timeout;
        private volatile boolean serving;
        private volatile boolean closed;
        private ByteBuffer output;
        private OresFuture<Void> pending;
        private final OresFuture<Void> closedFuture = new OresFuture<>();
        private volatile boolean closeRequested;
        private boolean surplus;

        Connection(SocketChannel channel) throws IOException {
            this.channel = channel;
            remote = (InetSocketAddress) channel.getRemoteAddress();
        }

        private Http1Input newDecoder() { return new Http1Input(bodyLimit, proxy, this::reserve); }

        /** Only the carrier turn that owns the decoder reserves or releases. */
        private boolean reserve(int bytes) {
            if (bodyBytes.addAndGet(bytes) > MAX_BODY_BYTES) {
                bodyBytes.addAndGet(-bytes);
                return false;
            }
            reserved += bytes;
            return true;
        }

        private synchronized void unreserve() {
            bodyBytes.addAndGet(-reserved);
            reserved = 0;
        }

        /** Runs once when this connection closes for any reason, or now if it already has. */
        void onClose(Runnable hook) {
            synchronized (this) {
                if (!closed) { closeHook = hook; return; }
            }
            hook.run();
        }

        /** Write what the socket takes now. Returns whether everything was written. */
        synchronized boolean writeNow(ByteBuffer[] buffers) throws IOException {
            if (closed || closeRequested) throw new IOException("HTTP socket closed");
            if (expired()) throw new InterruptedByTimeoutException();
            if (pending != null) throw new IOException("overlapping HTTP writes");
            int count = 0;
            long left = 0;
            while (count < buffers.length && buffers[count] != null) left += buffers[count++].remaining();
            if (left == 0) return true;
            return (count == 1 ? channel.write(buffers[0]) : channel.write(buffers, 0, count)) == left;
        }

        OresFuture<Void> close() {
            synchronized (this) {
                if (closeRequested || closed) return closedFuture;
                closeRequested = true;
            }
            publish(this::closeOnCarrier, this::closeOnCarrier);
            return closedFuture;
        }

        void closeOnCarrier() {
            OresFuture<Void> fail;
            Runnable hook;
            synchronized (this) {
                if (closed) return;
                hook = closeHook;
                closeHook = null;
                closed = true;
                closeRequested = true;
                if (watch != null) watch.cancelFromRuntime();
                try { channel.close(); } catch (IOException ignored) { }
                ready.closed(channel);
                fail = pending;
                pending = null;
                output = null;
            }
            unreserve();
            if (hook != null) hook.run();
            if (fail != null) fail.failFromRuntime(new IOException("HTTP connection closed before flush"));
            closedFuture.completeFromRuntime(null);
            retired(this);
        }

        void publish(Runnable next, Runnable denied) {
            CarrierHttpServer.this.publish(next, denied);
        }

        void publish(Runnable next) { publish(next, this::closeOnCarrier); }

        void waitFor(int op, Runnable next) {
            OresFuture<Integer> interest;
            synchronized (this) {
                if (closed || closeRequested) return;
                keepTransport();
                interest = ready.watchKept(channel, op, expires);
                watch = interest;
            }
            interest.whenCompleteRuntime((mask, failure) -> {
                try {
                    if (closed || closeRequested) return;
                    if (failure == null) publish(next);
                    else publish(() -> {
                        if (op == SelectionKey.OP_READ && failure instanceof InterruptedByTimeoutException)
                            readExpired();
                        else closeOnCarrier();
                    });
                } finally { retireTransport(); }
            });
        }

        private boolean expired() { return System.nanoTime() - expires >= 0; }

        private void readExpired() {
            if (closed || closeRequested) return;
            if (decoder != null && (!decoder.empty() || incoming.position() > 0)) reject(408);
            else closeOnCarrier();
        }

        private void reject(int status) {
            serving = true;
            // Rejection is itself a bounded terminal write after the read
            // deadline. No guest receives a malformed or incomplete request.
            expires = System.nanoTime() + Math.min(timeout, TimeUnit.SECONDS.toNanos(1));
            flush(ascii("HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n"))
                    .whenCompleteRuntime((ignored, failure) -> close());
        }

        void read() {
            if (closed || closeRequested || stopped) { closeOnCarrier(); return; }
            try {
                for (int round = 0; round < 8; round++) {
                    if (expired()) { readExpired(); return; }
                    if (incoming.position() > 0) {
                        incoming.flip();
                        Http1Input.Request request = decoder.feed(incoming);
                        incoming.compact();
                        if (request != null) {
                            if (expired()) { readExpired(); return; }
                            // The source HTTP profile has one request in flight.
                            // Never replay bytes already received behind that frame.
                            surplus = incoming.position() > 0;
                            serving = true;
                            decoder = null;
                            expires = System.nanoTime() + timeout;
                            if (stopped || closed || closeRequested) { closeOnCarrier(); return; }
                            receive.accept(new Exchange(this, request));
                            return;
                        }
                        if (decoder.takeContinue()) {
                            flush(ascii("HTTP/1.1 100 Continue\r\n\r\n")).whenCompleteRuntime((ignored, failure) -> {
                                if (failure == null) publish(this::read);
                                else close();
                            });
                            return;
                        }
                    }
                    int count = channel.read(incoming);
                    if (count == 0) { waitFor(SelectionKey.OP_READ, this::read); return; }
                    if (count < 0) { decoder.endOfInput(); closeOnCarrier(); return; }
                }
                publish(this::read);
            } catch (Http1Input.Failure invalid) {
                reject(invalid.status());
            } catch (IOException | RuntimeException failure) { closeOnCarrier(); }
        }

        void next(boolean reusable) {
            serving = false;
            unreserve();
            synchronized (this) { closeHook = null; }
            if (stopped || closed || closeRequested || surplus || !reusable) { close(); return; }
            expires = System.nanoTime() + timeout;
            decoder = newDecoder();
            // The next request is still a network round trip away, so a read now would find nothing.
            waitFor(SelectionKey.OP_READ, this::read);
        }

        OresFuture<Void> flush(byte[] bytes) {
            OresFuture<Void> written;
            synchronized (this) {
                if (closed || closeRequested) return OresFuture.failed(new IOException("HTTP socket closed"));
                if (pending != null) return OresFuture.failed(new IOException("overlapping HTTP writes"));
                if (bytes.length == 0) return OresFuture.completed(null);
                pending = written = new OresFuture<>();
                output = ByteBuffer.wrap(bytes);
            }
            if (CURRENT_TRANSPORT.get() == CarrierHttpServer.this) write();
            else publish(this::write);
            return written;
        }

        private void write() {
            OresFuture<Void> written = null;
            try {
                synchronized (this) {
                    if (closed || closeRequested || output == null) return;
                    if (expired()) throw new InterruptedByTimeoutException();
                    int limit = output.limit();
                    output.limit(Math.min(limit, output.position() + 65536));
                    channel.write(output);
                    output.limit(limit);
                    if (!output.hasRemaining()) {
                        output = null;
                        written = pending;
                        pending = null;
                    }
                }
                if (written != null) written.completeFromRuntime(null);
                else waitFor(SelectionKey.OP_WRITE, this::write);
            } catch (IOException | RuntimeException failure) { close(); }
        }
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.ISO_8859_1); }

    /** In-memory request for a single admitted message. The wire buffer spans
     * at most one guest operation. The next operation waits for its drain. */
    final class Exchange extends HttpExchange {
        private final String method, protocol, target;
        private final List<String> fields;
        private final int requestBytes;
        private final URI uri;
        private final Headers requestHeaders;
        private final boolean keepAlive;
        private final Connection connection;
        private final Headers headers = new Headers();
        private volatile InputStream input;
        private ByteArrayOutputStream wire = new ByteArrayOutputStream(256);
        private int status = -1;
        private boolean chunked, ending;
        private boolean progressiveHostStream;
        private volatile boolean wireSubmitted;
        private long remaining;
        private final OutputStream body = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}); }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) return;
                if (ending || status < 0 || (!chunked && length > remaining)
                        || length > bodyLimit || wire.size() > (long) bodyLimit + 65536 - length)
                    throw new IOException("invalid or oversized response operation");
                if (chunked) wire.writeBytes(ascii(Integer.toHexString(length) + "\r\n"));
                else remaining -= length;
                wire.write(bytes, offset, length);
                if (chunked) wire.writeBytes(ascii("\r\n"));
                if (progressiveHostStream) flushHostStream();
            }
        };

        Exchange(Connection connection, Http1Input.Request request) {
            this.connection = connection;
            method = request.method();
            protocol = request.protocol();
            target = request.target();
            fields = request.fields();
            requestBytes = request.body().length;
            uri = request.uri();
            requestHeaders = request.headers();
            keepAlive = request.keepAlive();
            input = new ByteArrayInputStream(request.body());
        }

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return headers; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public String getProtocol() { return protocol; }
        @Override public int getResponseCode() { return status; }
        @Override public InputStream getRequestBody() { return input; }
        @Override public OutputStream getResponseBody() { return body; }
        @Override public InetSocketAddress getLocalAddress() { return address; }
        @Override public InetSocketAddress getRemoteAddress() { return connection.remote; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public HttpPrincipal getPrincipal() { return null; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { throw new UnsupportedOperationException(); }
        @Override public void setStreams(InputStream in, OutputStream out) { throw new UnsupportedOperationException(); }

        @Override public void sendResponseHeaders(int code, long length) throws IOException {
            if (status != -1 || ending) throw new IOException("HTTP headers already sent");
            status = code;
            chunked = length == 0;
            remaining = Math.max(0, length);
            if (chunked) headers.set("Transfer-Encoding", "chunked");
            else if (code != 204 && code != 304 && !headers.containsKey("Content-Length"))
                headers.set("Content-Length", Long.toString(remaining));
            if (!keepAlive || stopped || connection.surplus) headers.set("Connection", "close");
            else if ("HTTP/1.0".equals(protocol)) headers.set("Connection", "keep-alive");
            wire.writeBytes(ascii("HTTP/1.1 " + code + " " + reason(code) + "\r\n"));
            for (var h : headers.entrySet()) {
                for (String value : h.getValue()) {
                    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                            || h.getKey().indexOf('\r') >= 0 || h.getKey().indexOf('\n') >= 0)
                        throw new IOException("invalid response field");
                    wire.writeBytes(ascii(h.getKey() + ": " + value + "\r\n"));
                    if (wire.size() > 65536) throw new IOException("oversized response header");
                }
            }
            wire.writeBytes(ascii("\r\n"));
            if (progressiveHostStream) flushHostStream();
        }

        /** The request target exactly as the client sent it. */
        String target() { return target; }
        /** Every request header as name, value pairs in wire order. */
        List<String> requestFields() { return fields; }
        int requestBytes() { return requestBytes; }

        void onClose(Runnable hook) { connection.onClose(hook); }
        SocketChannel channel() { return connection.channel; }

        private boolean http10() { return "HTTP/1.0".equals(protocol); }

        /** Whether a response with this status to this request carries no body. */
        boolean withoutBody(int code) {
            return method.equals("HEAD") || code == 204 || code == 205 || code == 304;
        }

        /** An undeclared length is sent chunked, or until close to an HTTP/1.0 client. */
        boolean relayChunks() { return !http10(); }

        /**
         * The complete head of a relayed response. Headers that the guest set replace
         * those of {@code origin}. From here on no other response can be sent.
         */
        byte[] relayHead(int code, long length, boolean bodyless, OriginClient.Head origin) throws IOException {
            if (status != -1 || ending || wireSubmitted) throw new IOException("HTTP headers already sent");
            status = code;
            ending = wireSubmitted = true;
            var head = new OriginClient.ByteString(1024);
            head.text("HTTP/1.1 "); head.text(Integer.toString(code)); head.add((byte) ' ');
            head.text(reason(code)); head.text("\r\n");
            if (origin != null) origin.copyTo(head, headers.keySet());
            for (var h : headers.entrySet()) for (String value : h.getValue()) head.field(h.getKey(), value);
            boolean untilClose = !bodyless && length < 0 && http10();
            if (code == 205) head.field("Content-Length", "0");
            else if (length >= 0 && code != 204) head.field("Content-Length", Long.toString(length));
            else if (!bodyless && !untilClose) head.field("Transfer-Encoding", "chunked");
            if (!keepAlive || stopped || connection.surplus || untilClose) {
                head.text("Connection: close\r\n");
                headers.set("Connection", "close");
            } else if (http10()) head.text("Connection: keep-alive\r\n");
            head.text("\r\n");
            return head.bytes();
        }

        boolean relayWrite(ByteBuffer[] output) throws IOException { return connection.writeNow(output); }
        void relayWritable(Runnable next) { connection.waitFor(SelectionKey.OP_WRITE, next); }

        /** Look for a client that closed while the relay waits for its origin. */
        boolean relayClientGone() {
            ByteBuffer incoming = connection.incoming;
            if (!incoming.hasRemaining()) return false;
            try {
                int count = connection.channel.read(incoming);
                if (count > 0) connection.surplus = true;
                return count < 0;
            } catch (IOException reset) { return true; }
        }

        /** Move the client bytes that arrived behind a CONNECT head into {@code target}. */
        void tunnelSurplus(ByteBuffer target) {
            connection.incoming.flip();
            target.put(connection.incoming);
            connection.incoming.clear();
        }

        /** The raw socket now belongs to a tunnel; no HTTP response can follow. */
        void tunnelStarted() {
            status = 200;
            ending = wireSubmitted = true;
        }

        /** Only the separately admitted trusted host InputStream producer calls
         * this; ordinary guest and carrier operations never wait synchronously. */
        void enableProgressiveHostStream() { progressiveHostStream = true; }

        private void flushHostStream() throws IOException {
            try { flush(false).get(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("HTTP response producer interrupted", interrupted);
            } catch (java.util.concurrent.ExecutionException failure) {
                throw new IOException("HTTP response producer flush failed", failure.getCause());
            }
        }

        OresFuture<Void> flush(boolean last) {
            if (ending) return OresFuture.failed(new IOException("HTTP exchange closed"));
            ending = last;
            if (last && remaining != 0) {
                close();
                return OresFuture.failed(new IOException("HTTP body truncated"));
            }
            if (last && chunked) wire.writeBytes(ascii("0\r\n\r\n"));
            byte[] bytes = wire.toByteArray();
            wire = new ByteArrayOutputStream(256);
            if (bytes.length != 0) wireSubmitted = true;
            return connection.flush(bytes);
        }

        void retire(boolean success) {
            input = InputStream.nullInputStream();
            if (!success) close();
            else connection.next(keepAlive && !"close".equalsIgnoreCase(headers.getFirst("Connection")));
        }

        boolean wireSubmitted() { return wireSubmitted; }

        void submit(Runnable work, Runnable denied) { connection.publish(work, denied); }

        OresFuture<Void> closeAsync() {
            input = InputStream.nullInputStream();
            return connection.close();
        }

        OresFuture<Void> reject(int code) {
            OresFuture<Void> result = new OresFuture<>();
            connection.publish(() -> {
                try {
                    if (wireSubmitted) throw new IOException("HTTP response already submitted");
                    if (status != -1) {
                        // Failed pre-wire preparation has no transport owner.
                        // Discard all staged headers and data before replacing it.
                        headers.clear();
                        wire = new ByteArrayOutputStream(256);
                        status = -1;
                        chunked = false;
                        ending = false;
                        remaining = 0;
                    }
                    headers.set("Connection", "close");
                    // A terminal error has its own bounded flush opportunity.
                    connection.expires = System.nanoTime() + Math.min(timeout, TimeUnit.SECONDS.toNanos(1));
                    sendResponseHeaders(code, -1);
                    flush(true).whenCompleteRuntime((ignored, error) ->
                            closeAsync().whenCompleteRuntime((closed, closeError) -> {
                                if (error == null) result.completeFromRuntime(null);
                                else result.failFromRuntime(error);
                            }));
                } catch (IOException | RuntimeException error) {
                    closeAsync().whenCompleteRuntime((closed, closeError) -> result.failFromRuntime(error));
                }
            }, () -> {
                connection.closeOnCarrier();
                result.failFromRuntime(new IOException("HTTP transport unavailable"));
            });
            return result;
        }

        @Override public void close() { closeAsync(); }
    }

    private static String reason(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 303 -> "See Other";
            case 307 -> "Temporary Redirect";
            case 308 -> "Permanent Redirect";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 413 -> "Content Too Large";
            case 417 -> "Expectation Failed";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "";
        };
    }
}
