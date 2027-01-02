package dev.oreslang.runtime;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.InterruptedByTimeoutException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pooled HTTP/1.1 origin connections and the proxy data path built on them.
 * Every socket is non-blocking. Work runs in bounded turns on the VM carriers,
 * so neither a slow origin nor a slow client holds a thread.
 *
 * <p>{@link #relay} and {@link #tunnel} move bytes between two sockets inside
 * the runtime. They read nothing while a write is pending, so each direction
 * needs one reused buffer of at most 64 KiB.</p>
 *
 * <p>A request is never retried. A connection returns to its pool only after
 * one exactly framed response.</p>
 */
public final class OriginClient implements AutoCloseable {
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int MAX_HEAD_BYTES = 32 * 1024;
    private static final int MAX_FIELDS = 100;
    private static final int MAX_ORIGINS = 64;
    /** Above this size a payload is written in place instead of being copied behind its head. */
    private static final int COPY_BELOW = 16 * 1024;
    private static final long SWEEP_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long BLOCKED_UPLOAD_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long CLIENT_PROBE_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] CHUNK_END = ascii("\r\n0\r\n\r\n");
    private static final byte[] LAST_CHUNK = ascii("0\r\n\r\n");

    private final NativeHttp http;
    private final ConcurrentHashMap<String, Origin> origins = new ConcurrentHashMap<>();
    private final Set<Tunnel> tunnels = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    OriginClient(NativeHttp http) { this.http = Objects.requireNonNull(http); }

    /** An ordinary, trappable guest error. The message never carries a header or body value. */
    static GuestOrdinaryThrow error(String message) {
        return GuestOrdinaryThrow.signal(GuestErrorValue.baseError(message));
    }

    private static Throwable guestError(Throwable failure, String fallback) {
        Throwable cause = OresFuture.unwrap(failure);
        if (cause instanceof GuestOrdinaryThrow || cause instanceof Error) return cause;
        if (cause instanceof InterruptedByTimeoutException) return error(fallback + ": deadline exceeded");
        return error(fallback);
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.ISO_8859_1); }

    // ---- reused direct buffers -------------------------------------------------

    private static final class Buffers {
        private static final int KEPT = 256;
        private static final ConcurrentLinkedQueue<ByteBuffer> FREE = new ConcurrentLinkedQueue<>();
        private static final AtomicInteger COUNT = new AtomicInteger();

        static ByteBuffer take() {
            ByteBuffer buffer = FREE.poll();
            if (buffer == null) return ByteBuffer.allocateDirect(BUFFER_BYTES);
            COUNT.decrementAndGet();
            return buffer.clear();
        }

        static void give(ByteBuffer buffer) {
            if (COUNT.incrementAndGet() <= KEPT) FREE.offer(buffer);
            else COUNT.decrementAndGet();
        }
    }

    // ---- names and addresses ----------------------------------------------------

    /** Canonical {@code IPv4:port}, or null. No name is ever resolved. */
    static String endpoint(String authority) {
        if (authority == null || authority.length() > 21) return null;
        int colon = authority.indexOf(':');
        if (colon < 7 || authority.indexOf(':', colon + 1) >= 0) return null;
        int dots = 0, start = 0;
        for (int i = 0; i <= colon; i++) {
            char ch = authority.charAt(i);
            if (ch == '.' || ch == ':') {
                if (decimal(authority, start, i, 255) < 0) return null;
                if (ch == '.') dots++;
                start = i + 1;
            }
        }
        return dots == 3 && decimal(authority, colon + 1, authority.length(), 65535) > 0 ? authority : null;
    }

    private static int decimal(String text, int from, int to, int max) {
        if (to <= from || to - from > 5 || text.charAt(from) == '0' && to - from > 1) return -1;
        int value = 0;
        for (int i = from; i < to; i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
        }
        return value > max ? -1 : value;
    }

    private static InetSocketAddress address(String endpoint) {
        int colon = endpoint.indexOf(':');
        String[] parts = endpoint.substring(0, colon).split("\\.");
        byte[] raw = new byte[4];
        for (int i = 0; i < 4; i++) raw[i] = (byte) Integer.parseInt(parts[i]);
        try {
            return new InetSocketAddress(java.net.InetAddress.getByAddress(raw),
                    Integer.parseInt(endpoint.substring(colon + 1)));
        } catch (java.net.UnknownHostException impossible) { throw new IllegalStateException(impossible); }
    }

    private record Url(String endpoint, String target) { }

    private static Url url(String text) {
        if (text == null || text.length() > 8192 || !text.startsWith("http://")) return null;
        int split = text.length();
        for (int i = 7; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch <= 0x20 || ch >= 0x7f || ch == '#' || ch == '\\') return null;
            if (split == text.length() && (ch == '/' || ch == '?')) split = i;
        }
        String authority = text.substring(7, split);
        String endpoint = endpoint(authority.indexOf(':') < 0 ? authority + ":80" : authority);
        if (endpoint == null) return null;
        String target = text.substring(split);
        return new Url(endpoint, target.startsWith("/") ? target : "/" + target);
    }

    /** Headers that belong to one connection, or that the runtime writes itself. */
    static boolean hopByHop(String name) {
        return switch (name.length()) {
            case 2 -> name.equalsIgnoreCase("TE");
            case 4 -> name.equalsIgnoreCase("Host");
            case 6 -> name.equalsIgnoreCase("Expect");
            case 7 -> name.equalsIgnoreCase("Trailer") || name.equalsIgnoreCase("Upgrade");
            case 10 -> name.equalsIgnoreCase("Connection") || name.equalsIgnoreCase("Keep-Alive");
            case 14 -> name.equalsIgnoreCase("Content-Length");
            case 16 -> name.equalsIgnoreCase("Proxy-Connection");
            case 17 -> name.equalsIgnoreCase("Transfer-Encoding");
            case 18 -> name.equalsIgnoreCase("Proxy-Authenticate");
            case 19 -> name.equalsIgnoreCase("Proxy-Authorization");
            default -> false;
        };
    }

    private static boolean tokenByte(int ch) {
        return ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9'
                || ch > 0 && ch < 0x7f && "!#$%&'*+-.^_`|~".indexOf(ch) >= 0;
    }

    /** Flat name, value pairs from the guest's {@code Array<(String,String)>}. */
    private static List<String> guestHeaders(List<?> raw) {
        if (raw == null || raw.size() > MAX_FIELDS) throw error("invalid HTTP request headers");
        List<String> fields = new ArrayList<>(raw.size() * 2);
        long bytes = 0;
        for (Object item : raw) {
            Object name, value;
            if (item instanceof List<?> pair && pair.size() == 2) { name = pair.get(0); value = pair.get(1); }
            else if (item instanceof Map.Entry<?, ?> pair) { name = pair.getKey(); value = pair.getValue(); }
            else throw error("invalid HTTP request headers");
            if (!(name instanceof String key) || !(value instanceof String text) || key.isEmpty())
                throw error("invalid HTTP request headers");
            for (int i = 0; i < key.length(); i++)
                if (!tokenByte(key.charAt(i))) throw error("invalid HTTP request header name");
            if (hopByHop(key)) throw error("transport-owned HTTP request header");
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch < 0x20 && ch != '\t' || ch == 0x7f || ch > 0xff) throw error("invalid HTTP request header value");
            }
            bytes += key.length() + text.length() + 4L;
            if (bytes > MAX_HEAD_BYTES) throw error("HTTP request headers too large");
            fields.add(key);
            fields.add(text);
        }
        return fields;
    }

    // ---- pools --------------------------------------------------------------------

    /** Opens no socket. Throws an ordinary error for a bad or repeated configuration. */
    public void configure(String text, long connections, long waiters, long idleMs, long ageMs, long timeoutMs) {
        if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP origin pools belong to the supervisor");
        Url url = url(text);
        if (url == null || !url.target.equals("/") || connections < 1 || connections > 1024
                || waiters < 0 || waiters > 65536 || idleMs < 1 || idleMs > 3_600_000 || ageMs < idleMs
                || ageMs > 86_400_000 || timeoutMs < 1 || timeoutMs > 120_000)
            throw error("invalid HTTP origin pool configuration");
        synchronized (this) {
            if (closed || origins.size() >= MAX_ORIGINS || origins.containsKey(url.endpoint))
                throw error("duplicate or excessive HTTP origin pools");
            origins.put(url.endpoint, new Origin(url.endpoint, (int) connections, (int) waiters,
                    TimeUnit.MILLISECONDS.toNanos(idleMs), TimeUnit.MILLISECONDS.toNanos(ageMs),
                    TimeUnit.MILLISECONDS.toNanos(timeoutMs)));
        }
    }

    public boolean configured(String text) {
        Url url = url(text);
        return url != null && origins.containsKey(url.endpoint);
    }

    /** Live and idle sockets and total connects of one origin. Host and test observation only. */
    long[] counters(String endpoint) {
        Origin origin = origins.get(endpoint);
        synchronized (origin) { return new long[] {origin.live, origin.idle.size(), origin.connects, origin.reuses}; }
    }

    private final class Link {
        final Origin origin;
        final long created = System.nanoTime();
        SocketChannel channel;
        long idleSince;
        Link(Origin origin) { this.origin = origin; }

        void close() {
            SocketChannel open = channel;
            if (open != null) closeKept(open);
        }

        /** An idle origin socket must be silent. Bytes or an EOF make it unusable. */
        boolean silent() {
            try { return channel.read(ByteBuffer.allocate(1)) == 0; }
            catch (IOException broken) { return false; }
        }
    }

    private final class Origin {
        final String endpoint;
        final InetSocketAddress address;
        final int maxConnections, maxWaiters;
        final long idleNanos, ageNanos, timeoutNanos;
        final ArrayDeque<Link> idle = new ArrayDeque<>();
        final ArrayDeque<Call> waiters = new ArrayDeque<>();
        final Set<Expiring> active = ConcurrentHashMap.newKeySet();
        int live;
        long connects, reuses, sweepAt;
        OresFuture<Void> sweep;

        Origin(String endpoint, int maxConnections, int maxWaiters, long idleNanos, long ageNanos, long timeoutNanos) {
            this.endpoint = endpoint;
            this.address = address(endpoint);
            this.maxConnections = maxConnections;
            this.maxWaiters = maxWaiters;
            this.idleNanos = idleNanos;
            this.ageNanos = ageNanos;
            this.timeoutNanos = timeoutNanos;
        }

        /** An idle link, a new unconnected link, or null when the call was queued. */
        Link acquire(Call call) {
            while (true) {
                Link link;
                synchronized (this) {
                    expireIdle(System.nanoTime());
                    if (!waiters.isEmpty()) link = null;
                    else if ((link = idle.pollLast()) == null && live < maxConnections) {
                        live++;
                        connects++;
                        return new Link(this);
                    }
                    if (link == null) {
                        if (closed) throw error("HTTP origin pool closed");
                        if (waiters.size() >= maxWaiters) throw error("HTTP connection admission queue full");
                        waiters.addLast(call);
                        armSweep(System.nanoTime() + SWEEP_NANOS);
                        return null;
                    }
                }
                if (link.silent()) {
                    synchronized (this) { reuses++; }
                    return link;
                }
                release(link, false);
            }
        }

        void release(Link link, boolean reusable) {
            Call next;
            Link granted = null;
            synchronized (this) {
                long now = System.nanoTime();
                if (!reusable || closed || now - link.created >= ageNanos) {
                    link.close();
                    live--;
                    link = null;
                }
                next = closed ? null : waiters.pollFirst();
                if (next != null) {
                    if (link != null) { granted = link; reuses++; }
                    else { live++; connects++; granted = new Link(this); }
                } else if (link != null) {
                    link.idleSince = now;
                    idle.addLast(link);
                    armSweep(now + idleNanos);
                }
            }
            if (next != null) {
                Call call = next;
                Link owned = granted;
                execute(() -> call.granted(owned), () -> call.granted(owned));
            }
        }

        private void expireIdle(long now) {
            for (Link oldest; (oldest = idle.peekFirst()) != null; ) {
                if (now - oldest.idleSince < idleNanos) break;
                idle.pollFirst().close();
                live--;
            }
            if (!idle.isEmpty()) for (Iterator<Link> links = idle.iterator(); links.hasNext(); ) {
                Link link = links.next();
                if (now - link.created < ageNanos) continue;
                link.close();
                links.remove();
                live--;
            }
        }

        /** Caller holds the origin lock. One timer serves idle expiry, waiters and abandoned responses. */
        private void armSweep(long at) {
            if (closed || sweep != null && sweepAt - at <= 0) return;
            OresFuture<Void> earlier = sweep;
            sweepAt = at;
            OresFuture<Void> timer = http.vm().nioReadiness().afterNanos(Math.max(0, at - System.nanoTime()));
            sweep = timer;
            if (earlier != null) earlier.cancelFromRuntime();
            timer.whenCompleteRuntime((ignored, failure) -> {
                if (failure == null) execute(() -> sweep(timer), () -> { });
            });
        }

        void watch(Expiring work) {
            active.add(work);
            synchronized (this) { armSweep(System.nanoTime() + SWEEP_NANOS); }
        }

        private void sweep(OresFuture<Void> timer) {
            List<Expiring> expired = new ArrayList<>();
            long now = System.nanoTime();
            synchronized (this) {
                if (sweep != timer) return;
                sweep = null;
                expireIdle(now);
                for (Iterator<Call> queued = waiters.iterator(); queued.hasNext(); ) {
                    Call call = queued.next();
                    if (now - call.deadline < 0) continue;
                    queued.remove();
                    expired.add(call);
                }
                for (Expiring work : active) if (now - work.deadline() >= 0) expired.add(work);
                if (!waiters.isEmpty() || !active.isEmpty()) armSweep(now + SWEEP_NANOS);
                else if (!idle.isEmpty()) armSweep(idle.peekFirst().idleSince + idleNanos);
            }
            for (Expiring work : expired) work.expire();
        }

        void close() {
            List<Expiring> open = new ArrayList<>();
            synchronized (this) {
                if (sweep != null) sweep.cancel(false);
                for (Link link : idle) { link.close(); live--; }
                idle.clear();
                open.addAll(waiters);
                waiters.clear();
                open.addAll(active);
            }
            for (Expiring work : open) work.expire();
        }
    }

    /** Close a socket that the reactor keeps registered between watches. */
    private void closeKept(SocketChannel channel) {
        try { channel.close(); } catch (IOException ignored) { }
        try { http.vm().nioReadiness().closed(channel); }
        catch (IllegalStateException stopped) { /* The reactor has closed its selector. */ }
    }

    private interface Expiring {
        long deadline();
        void expire();
    }

    /** Run one bounded turn on a VM carrier. */
    private void execute(Runnable work, Runnable denied) {
        OresVM vm = http.vm();
        if (vm == null) throw new IllegalStateException("HTTP origin client requires a VM");
        var turn = new LocalityCarrierPool.TransportTurn() {
            @Override public void run() { work.run(); }
            @Override public void discard() { denied.run(); }
        };
        try { vm.executeTransport(turn); }
        catch (RejectedExecutionException closing) { turn.discard(); }
    }

    @FunctionalInterface private interface Step {
        /** Runs under the operation's monitor; the returned action runs after it is released. */
        Runnable run() throws IOException;
    }

    // ---- one request --------------------------------------------------------------

    public OresFuture<Object> request(String method, String text, List<?> headers) {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return OresFuture.failed(
                error("HTTP request method requires a request body API"));
        try {
            Url url = admit(text, "http.request");
            List<String> fields = guestHeaders(headers);
            ByteString head = requestHead(method, url);
            for (int i = 0; i < fields.size(); i += 2) head.field(fields.get(i), fields.get(i + 1));
            head.add(CRLF);
            return send(origin(url), method, new byte[][] {head.bytes()});
        } catch (GuestOrdinaryThrow denied) { return OresFuture.failed(denied); }
    }

    /**
     * @param inbound flat name, value pairs of the client's request, in wire order
     * @param body the client's request body, or null when it declared none
     */
    OresFuture<Object> forward(List<String> inbound, byte[] body, boolean chunked,
                               String method, String text, List<?> headers, long maxBody) {
        try {
            if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS").contains(method))
                throw error("unsupported HTTP forward method");
            if (maxBody < 0 || maxBody > Integer.MAX_VALUE) throw error("invalid HTTP forward body limit");
            Url url = admit(text, "http.forward");
            List<String> replacing = guestHeaders(headers);
            if (body != null && body.length > maxBody) throw error("HTTP request body exceeds its forward limit");
            Set<String> listed = connectionNames(inbound);
            ByteString head = requestHead(method, url);
            for (int i = 0; i < inbound.size(); i += 2) {
                String name = inbound.get(i);
                if (hopByHop(name) || listed != null && listed.contains(name.toLowerCase(java.util.Locale.ROOT))) continue;
                boolean replaced = false;
                for (int j = 0; j < replacing.size() && !replaced; j += 2) replaced = name.equalsIgnoreCase(replacing.get(j));
                if (!replaced) head.field(name, inbound.get(i + 1));
            }
            for (int i = 0; i < replacing.size(); i += 2)
                if (!replacing.get(i + 1).isEmpty()) head.field(replacing.get(i), replacing.get(i + 1));
            if (head.size() > 2 * MAX_HEAD_BYTES) throw error("HTTP request headers too large");
            byte[][] wire;
            if (body == null) {
                head.add(CRLF);
                wire = new byte[][] {head.bytes()};
            } else if (!chunked) {
                head.field("Content-Length", Integer.toString(body.length));
                head.add(CRLF);
                wire = new byte[][] {head.bytes(), body};
            } else {
                head.field("Transfer-Encoding", "chunked");
                head.add(CRLF);
                if (body.length == 0) {
                    head.add(LAST_CHUNK);
                    wire = new byte[][] {head.bytes()};
                } else {
                    head.text(Integer.toHexString(body.length));
                    head.add(CRLF);
                    wire = new byte[][] {head.bytes(), body, CHUNK_END};
                }
            }
            return send(origin(url), method, wire);
        } catch (GuestOrdinaryThrow denied) { return OresFuture.failed(denied); }
    }

    private static Set<String> connectionNames(List<String> fields) {
        Set<String> names = null;
        for (int i = 0; i < fields.size(); i += 2) {
            if (!fields.get(i).equalsIgnoreCase("Connection")) continue;
            String value = fields.get(i + 1);
            if (value.equalsIgnoreCase("keep-alive") || value.equalsIgnoreCase("close")) continue;
            if (names == null) names = new HashSet<>();
            for (String name : value.split(",")) names.add(name.trim().toLowerCase(java.util.Locale.ROOT));
        }
        return names;
    }

    private Url admit(String text, String api) {
        Url url = url(text);
        if (url == null) throw error("invalid HTTP origin URL");
        permit(url.endpoint, api);
        return url;
    }

    private void permit(String endpoint, String api) {
        if (closed) throw error("HTTP client closed");
        try { http.requireConnect(endpoint, api); }
        catch (RuntimeException denied) { throw error("HTTP connect origin denied"); }
    }

    private Origin origin(Url url) {
        Origin origin = origins.get(url.endpoint);
        if (origin == null) throw error("HTTP origin pool unavailable");
        return origin;
    }

    private static ByteString requestHead(String method, Url url) {
        ByteString head = new ByteString(512);
        head.text(method); head.add((byte) ' '); head.text(url.target);
        head.text(" HTTP/1.1\r\nHost: "); head.text(url.endpoint); head.add(CRLF);
        return head;
    }

    private OresFuture<Object> send(Origin origin, String method, byte[][] wire) {
        Call call = new Call(origin, method.equals("HEAD"), wire, http.exchangeOwner());
        if (ActorRuntime.inActorExecution()) ActorRuntime.currentActorRuntime().ownCurrentActorFuture(call.result);
        call.start();
        return call.result;
    }

    /** Growable ISO-8859-1 bytes without a String or a synchronized stream per field. */
    static final class ByteString {
        private byte[] bytes;
        private int size;
        ByteString(int capacity) { bytes = new byte[capacity]; }
        int size() { return size; }

        private void room(int extra) {
            if (size + extra > bytes.length) bytes = Arrays.copyOf(bytes, Math.max(size + extra, bytes.length * 2));
        }
        void add(byte value) { room(1); bytes[size++] = value; }
        void add(byte[] value) { add(value, 0, value.length); }
        void add(byte[] value, int from, int to) {
            room(to - from);
            System.arraycopy(value, from, bytes, size, to - from);
            size += to - from;
        }
        @SuppressWarnings("deprecation") void text(String value) {
            int length = value.length();
            room(length);
            value.getBytes(0, length, bytes, size);
            size += length;
        }
        void field(String name, String value) {
            text(name); add((byte) ':'); add((byte) ' '); text(value); add(CRLF);
        }
        byte[] bytes() { return Arrays.copyOf(bytes, size); }
    }

    private final class Call implements Expiring {
        final Origin origin;
        final boolean headRequest;
        final Object owner;
        final long deadline;
        final OresFuture<Object> result = new OresFuture<>(this::expire);
        private final byte[][] wire;
        private int part, offset, scanned;
        private Link link;
        private ByteBuffer buffer;
        private OresFuture<Integer> watch;
        private boolean over, connecting, reusable = true;

        Call(Origin origin, boolean headRequest, byte[][] wire, Object owner) {
            this.origin = origin;
            this.headRequest = headRequest;
            this.wire = wire;
            this.owner = owner;
            deadline = System.nanoTime() + origin.timeoutNanos;
        }

        @Override public long deadline() { return deadline; }

        void start() {
            origin.watch(this);
            Link ready;
            try { ready = origin.acquire(this); }
            catch (GuestOrdinaryThrow rejected) { finish(rejected); return; }
            if (ready != null) granted(ready);
        }

        void granted(Link granted) {
            synchronized (this) {
                if (!over) { link = granted; granted = null; }
            }
            if (granted != null) { origin.release(granted, granted.channel != null); return; }
            turn(link.channel == null ? this::connect : this::write);
        }

        private void turn(Step step) {
            Runnable after;
            synchronized (this) {
                if (over) return;
                try { after = step.run(); }
                catch (IOException | RuntimeException failure) {
                    after = fail(guestError(failure, "HTTP origin request failed"));
                }
            }
            if (after != null) after.run();
        }

        private Runnable await(int operation, long until, Step next) {
            OresFuture<Integer> interest = http.vm().nioReadiness().watchKept(link.channel, operation, until);
            watch = interest;
            interest.whenCompleteRuntime((mask, failure) -> {
                if (interest.isCancelled()) return;
                Throwable cause = failure == null ? null : OresFuture.unwrap(failure);
                Step resumed = cause == null || cause instanceof InterruptedByTimeoutException
                        && System.nanoTime() - deadline < 0 ? next : () -> {
                    if (cause instanceof InterruptedByTimeoutException) throw error("HTTP origin request failed: deadline exceeded");
                    throw new IOException(cause);
                };
                execute(() -> turn(resumed), () -> finish(error("HTTP client closed")));
            });
            return null;
        }

        private Runnable connect() throws IOException {
            if (!connecting) {
                link.channel = SocketChannel.open();
                link.channel.configureBlocking(false);
                link.channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                connecting = true;
                if (!link.channel.connect(origin.address)) return await(SelectionKey.OP_CONNECT, deadline, this::connect);
            } else if (!link.channel.finishConnect()) return await(SelectionKey.OP_CONNECT, deadline, this::connect);
            return write();
        }

        private Runnable write() throws IOException {
            if (buffer == null) buffer = Buffers.take();
            while (true) {
                while (part < wire.length && buffer.hasRemaining()) {
                    int amount = Math.min(buffer.remaining(), wire[part].length - offset);
                    buffer.put(wire[part], offset, amount);
                    if ((offset += amount) == wire[part].length) { part++; offset = 0; }
                }
                buffer.flip();
                if (!buffer.hasRemaining()) {
                    // The origin needs at least a round trip, so wait first and do not hold a buffer.
                    Buffers.give(buffer);
                    buffer = null;
                    return await(SelectionKey.OP_READ, deadline, this::readHead);
                }
                try { link.channel.write(buffer); }
                catch (IOException stopped) {
                    // The origin may have answered before it stopped reading.
                    reusable = false;
                    buffer.clear();
                    return readHead();
                }
                boolean blocked = buffer.hasRemaining();
                buffer.compact();
                if (!blocked) continue;
                ByteBuffer early = Buffers.take();
                int count = link.channel.read(early);
                if (count == 0) {
                    Buffers.give(early);
                    return await(SelectionKey.OP_WRITE,
                            Math.min(deadline, System.nanoTime() + BLOCKED_UPLOAD_POLL_NANOS), this::write);
                }
                // An early final response ends the upload and this connection.
                reusable = false;
                Buffers.give(buffer);
                buffer = early;
                if (count < 0) throw new IOException("HTTP origin closed");
                Runnable done = parse();
                return done != null ? done : readHead();
            }
        }

        private Runnable readHead() throws IOException {
            if (buffer == null) buffer = Buffers.take();
            while (true) {
                int count = link.channel.read(buffer);
                if (count < 0) throw new IOException("HTTP origin closed before its response");
                if (count == 0) {
                    if (buffer.position() == 0) { Buffers.give(buffer); buffer = null; }
                    return await(SelectionKey.OP_READ, deadline, this::readHead);
                }
                Runnable done = parse();
                if (done != null) return done;
            }
        }

        /** Returns the completion, or null when more head bytes are needed. */
        private Runnable parse() throws IOException {
            while (true) {
                int end = headEnd(buffer, Math.max(0, scanned - 3), buffer.position());
                scanned = buffer.position();
                if (end < 0) {
                    if (scanned >= MAX_HEAD_BYTES) throw error("HTTP origin response head too large");
                    return null;
                }
                if (end > MAX_HEAD_BYTES) throw error("HTTP origin response head too large");
                byte[] raw = new byte[end];
                buffer.get(0, raw);
                Head head = new Head(raw, headRequest);
                if (head.status >= 200) {
                    buffer.flip().position(end);
                    Stream stream = new Stream(link, buffer, head, deadline, reusable);
                    Response response = new Response(owner, head, stream);
                    over = true;
                    link = null;
                    buffer = null;
                    origin.active.remove(this);
                    return () -> {
                        stream.open();
                        if (!result.completeFromRuntime(response)) stream.close();
                    };
                }
                if (head.status == 101) throw error("unexpected HTTP origin protocol switch");
                buffer.flip().position(end);
                buffer.compact();
                scanned = 0;
            }
        }

        private Runnable fail(Throwable cause) {
            over = true;
            Link owned = link;
            link = null;
            if (watch != null) watch.cancelFromRuntime();
            if (buffer != null) { Buffers.give(buffer); buffer = null; }
            return () -> {
                origin.active.remove(this);
                if (owned != null) origin.release(owned, false);
                result.failFromRuntime(cause);
            };
        }

        private void finish(Throwable cause) {
            Runnable after;
            synchronized (this) {
                if (over) return;
                after = fail(cause);
            }
            after.run();
        }

        /** Deadline, actor cancellation or client shutdown. */
        @Override public void expire() {
            synchronized (origin) { origin.waiters.remove(this); }
            finish(error(closed ? "HTTP client closed" : "HTTP origin request failed: deadline exceeded"));
        }
    }

    private static int headEnd(ByteBuffer bytes, int from, int to) {
        for (int i = from + 3; i < to; i++) {
            byte last = bytes.get(i);
            if (last == '\n') {
                if (bytes.get(i - 1) == '\r' && bytes.get(i - 2) == '\n' && bytes.get(i - 3) == '\r') return i + 1;
            } else if (last != '\r') i++;
        }
        return -1;
    }

    // ---- origin response head -------------------------------------------------------

    /** One strictly parsed final or interim response head. Field values stay bytes until asked for. */
    static final class Head {
        final int status;
        final boolean bodyless, keepAlive, chunked;
        /** Declared Content-Length, or -1. */
        final long declared;
        private final byte[] raw;
        private int[] fields = new int[16 * 4];
        private int count;
        private final Set<String> listed;

        Head(byte[] raw, boolean headRequest) throws IOException {
            this.raw = raw;
            if (raw.length < 17 || raw[0] != 'H' || raw[1] != 'T' || raw[2] != 'T' || raw[3] != 'P' || raw[4] != '/'
                    || raw[5] != '1' || raw[6] != '.' || raw[7] != '1' && raw[7] != '0' || raw[8] != ' '
                    || raw[12] != ' ' && raw[12] != '\r') throw bad();
            int code = 0;
            for (int i = 9; i < 12; i++) {
                if (raw[i] < '0' || raw[i] > '9') throw bad();
                code = code * 10 + raw[i] - '0';
            }
            if (code < 100 || code > 599) throw bad();
            status = code;
            int at = lineEnd(12) + 2;
            long length = -1;
            boolean isChunked = false, close = raw[7] == '0';
            Set<String> names = null;
            while (raw[at] != '\r') {
                int nameStart = at;
                while (tokenByte(raw[at])) at++;
                if (at == nameStart || raw[at] != ':') throw bad();
                int nameEnd = at, end = lineEnd(at + 1);
                int from = nameEnd + 1, to = end;
                while (from < to && (raw[from] == ' ' || raw[from] == '\t')) from++;
                while (to > from && (raw[to - 1] == ' ' || raw[to - 1] == '\t')) to--;
                if (count == MAX_FIELDS) throw bad();
                if (count * 4 == fields.length) fields = Arrays.copyOf(fields, fields.length * 2);
                int slot = count++ * 4;
                fields[slot] = nameStart; fields[slot + 1] = nameEnd; fields[slot + 2] = from; fields[slot + 3] = to;
                int size = nameEnd - nameStart;
                if (size == 14 && same(nameStart, nameEnd, "Content-Length")) {
                    if (length >= 0 || to == from || to - from > 18) throw bad();
                    length = 0;
                    for (int i = from; i < to; i++) {
                        if (raw[i] < '0' || raw[i] > '9') throw bad();
                        length = length * 10 + raw[i] - '0';
                    }
                } else if (size == 17 && same(nameStart, nameEnd, "Transfer-Encoding")) {
                    if (isChunked || !same(from, to, "chunked") || raw[7] == '0') throw bad();
                    isChunked = true;
                } else if (size == 10 && same(nameStart, nameEnd, "Connection")) {
                    if (!same(from, to, "keep-alive")) for (String option : string(from, to).split(",")) {
                        String name = option.trim().toLowerCase(java.util.Locale.ROOT);
                        if (name.equals("close")) close = true;
                        else if (!name.equals("keep-alive") && !name.isEmpty()) {
                            if (names == null) names = new HashSet<>();
                            names.add(name);
                        }
                    }
                }
                at = end + 2;
            }
            if (isChunked && length >= 0 || isChunked && (code == 204 || code < 200)) throw bad();
            bodyless = headRequest || code < 200 || code == 204 || code == 304;
            // Undeclared bytes after a 204 would be read as the next response.
            keepAlive = !close && !(code == 204 && length > 0);
            chunked = isChunked;
            declared = length;
            listed = names;
        }

        private static IOException bad() { return new IOException("invalid HTTP origin response"); }

        private int lineEnd(int at) throws IOException {
            while (true) {
                int ch = raw[at];
                if (ch == '\r') {
                    if (raw[at + 1] != '\n') throw bad();
                    return at;
                }
                if (ch >= 0 && ch < 0x20 && ch != '\t' || ch == 0x7f) throw bad();
                at++;
            }
        }

        private boolean same(int from, int to, String name) {
            if (to - from != name.length()) return false;
            for (int i = from; i < to; i++) {
                int a = raw[i], b = name.charAt(i - from);
                if (a != b && ((a | 0x20) != (b | 0x20) || (a | 0x20) < 'a' || (a | 0x20) > 'z')) return false;
            }
            return true;
        }

        private String string(int from, int to) { return new String(raw, from, to - from, StandardCharsets.ISO_8859_1); }
        int count() { return count; }
        String name(int index) { return string(fields[index * 4], fields[index * 4 + 1]); }
        String value(int index) { return string(fields[index * 4 + 2], fields[index * 4 + 3]); }
        boolean named(int index, String name) { return same(fields[index * 4], fields[index * 4 + 1], name); }

        private boolean endToEnd(int index) {
            int size = fields[index * 4 + 1] - fields[index * 4];
            boolean candidate = size <= 19 && switch (size) {
                case 2, 4, 6, 7, 10, 14, 16, 17, 18, 19 -> true;
                default -> false;
            };
            if (candidate && hopByHop(name(index))) return false;
            return listed == null || !listed.contains(name(index).toLowerCase(java.util.Locale.ROOT));
        }

        /** Append every end-to-end field that {@code replaced} does not name. */
        void copyTo(ByteString target, Set<String> replaced) {
            next:
            for (int i = 0; i < count; i++) {
                if (!endToEnd(i)) continue;
                for (String name : replaced) if (named(i, name)) continue next;
                int slot = i * 4;
                target.add(raw, fields[slot], fields[slot + 1]);
                target.add((byte) ':'); target.add((byte) ' ');
                target.add(raw, fields[slot + 2], fields[slot + 3]);
                target.add(CRLF);
            }
        }
    }

    // ---- origin response body -------------------------------------------------------

    /**
     * The body of one response. The unread payload is always
     * {@code [position, limit)} of the buffer; chunk framing is removed in place.
     */
    final class Stream implements Expiring {
        private static final int FIXED = 0, CHUNKED = 1, UNTIL_EOF = 2;
        private static final int SIZE = 0, EXTENSION = 1, SIZE_LF = 2, DATA = 3, DATA_CR = 4, DATA_LF = 5,
                TRAILER = 6, TRAILER_LF = 7;
        final Head head;
        private final long deadline;
        private final Origin origin;
        private Link link;
        private ByteBuffer buffer;
        private final int mode;
        private long remaining;
        private boolean complete, reusable, released;
        private Throwable failure;
        private Runnable interrupted;
        private OresFuture<Integer> watch;
        private int chunkPhase = SIZE, lineBytes, chunkDigits, trailerBytes;
        private final ByteString trailer = new ByteString(0);

        private Stream(Link link, ByteBuffer buffer, Head head, long deadline, boolean reusable) throws IOException {
            this.link = link;
            this.origin = link.origin;
            this.buffer = buffer;
            this.head = head;
            this.deadline = deadline;
            this.reusable = reusable && head.keepAlive;
            if (head.bodyless) { mode = FIXED; remaining = 0; }
            else if (head.chunked) mode = CHUNKED;
            else if (head.declared >= 0) { mode = FIXED; remaining = head.declared; }
            else { mode = UNTIL_EOF; this.reusable = false; }
            decode();
        }

        /** Publish: return a finished connection, or watch an unfinished one for its deadline. */
        private void open() {
            Link finished;
            synchronized (this) { finished = finishedLink(); }
            if (finished != null) origin.release(finished, reusable);
            else if (!released) origin.watch(this);
        }

        private Link finishedLink() {
            if (!complete || released) return null;
            released = true;
            Link owned = link;
            link = null;
            return owned;
        }

        private void requireOwner(Object owner) { checkOwner(owner); }

        @Override public long deadline() { return deadline; }
        @Override public void expire() {
            abort(error(closed ? "HTTP client closed" : "HTTP origin body failed: deadline exceeded"));
        }

        void close() { abort(error("HTTP response is closed")); }

        private void abort(Throwable cause) {
            Link owned = null;
            Runnable notify;
            synchronized (this) {
                if (failure == null) failure = cause;
                if (watch != null) { watch.cancelFromRuntime(); watch = null; }
                if (buffer != null) { Buffers.give(buffer); buffer = null; }
                if (!released) { released = true; owned = link; link = null; }
                notify = interrupted;
                interrupted = null;
            }
            origin.active.remove(this);
            if (owned != null) origin.release(owned, complete && reusable);
            if (notify != null) notify.run();
        }

        private boolean hasPayload() { return buffer != null && buffer.hasRemaining(); }

        /** The consumer has used the whole payload. */
        private void drained() {
            if (buffer != null && !buffer.hasRemaining()) { Buffers.give(buffer); buffer = null; }
        }

        private void requireLive() {
            if (failure instanceof GuestOrdinaryThrow ordinary) throw ordinary;
            if (failure != null) throw error("HTTP origin body failed");
        }

        /**
         * Read once and decode. Returns false when the socket has nothing yet.
         * Caller holds this monitor, has no payload left, and the body is not complete.
         */
        private boolean fill() throws IOException {
            requireLive();
            if (buffer == null) buffer = Buffers.take();
            buffer.clear();
            int count;
            try { count = link.channel.read(buffer); }
            catch (IOException reset) { throw error("HTTP origin body failed: connection reset"); }
            buffer.flip();
            if (count == 0) { Buffers.give(buffer); buffer = null; return false; }
            if (count < 0) {
                if (mode != UNTIL_EOF) throw error("HTTP origin body failed: truncated");
                complete = true;
                drained();
            } else decode();
            return true;
        }

        private void decode() throws IOException {
            if (mode == FIXED) {
                if (buffer.remaining() > remaining) {
                    // Bytes behind the declared body: never reuse this connection.
                    buffer.limit(buffer.position() + (int) remaining);
                    reusable = false;
                }
                remaining -= buffer.remaining();
                complete = remaining == 0;
            } else if (mode == CHUNKED) decodeChunks();
            drained();
        }

        private void decodeChunks() throws IOException {
            int read = buffer.position(), end = buffer.limit(), start = read, write = read;
            while (read < end && !complete) {
                if (chunkPhase == DATA) {
                    int amount = (int) Math.min(remaining, end - read);
                    if (write != read) buffer.put(write, buffer, read, amount);
                    write += amount;
                    read += amount;
                    if ((remaining -= amount) == 0) chunkPhase = DATA_CR;
                    continue;
                }
                int ch = buffer.get(read++);
                switch (chunkPhase) {
                    case SIZE -> {
                        int digit = Character.digit(ch, 16);
                        if (digit >= 0 && ch > 0) {
                            if (++chunkDigits > 15) throw badChunk();
                            remaining = remaining << 4 | digit;
                        } else {
                            if (chunkDigits == 0) throw badChunk();
                            if (ch == '\r') chunkPhase = SIZE_LF;
                            else if (ch == ';' || ch == ' ' || ch == '\t') chunkPhase = EXTENSION;
                            else throw badChunk();
                        }
                    }
                    case EXTENSION -> {
                        if (++lineBytes > 1024) throw badChunk();
                        if (ch == '\r') chunkPhase = SIZE_LF;
                        else if (ch >= 0 && ch < 0x20 && ch != '\t' || ch == 0x7f) throw badChunk();
                    }
                    case SIZE_LF -> {
                        if (ch != '\n') throw badChunk();
                        chunkPhase = remaining == 0 ? TRAILER : DATA;
                        chunkDigits = lineBytes = 0;
                    }
                    case DATA_CR -> {
                        if (ch != '\r') throw badChunk();
                        chunkPhase = DATA_LF;
                    }
                    case DATA_LF -> {
                        if (ch != '\n') throw badChunk();
                        chunkPhase = SIZE;
                    }
                    case TRAILER -> {
                        if (++trailerBytes > 8192) throw badChunk();
                        if (ch == '\r') chunkPhase = TRAILER_LF;
                        else if (ch >= 0 && ch < 0x20 && ch != '\t' || ch == 0x7f) throw badChunk();
                        else trailer.add((byte) ch);
                    }
                    case TRAILER_LF -> {
                        if (ch != '\n') throw badChunk();
                        if (trailer.size == 0) complete = true;
                        else checkTrailer();
                        chunkPhase = TRAILER;
                    }
                    default -> throw new IllegalStateException();
                }
            }
            if (complete && read < end) reusable = false;
            buffer.limit(write).position(start);
        }

        /** Trailers are validated and dropped. One that could change framing is an attack. */
        private void checkTrailer() throws IOException {
            String line = new String(trailer.bytes, 0, trailer.size, StandardCharsets.ISO_8859_1);
            trailer.size = 0;
            int colon = line.indexOf(':');
            if (colon <= 0 || hopByHop(line.substring(0, colon))) throw badChunk();
            for (int i = 0; i < colon; i++) if (!tokenByte(line.charAt(i))) throw badChunk();
        }

        private static IOException badChunk() { return new IOException("invalid HTTP origin chunk"); }

        /** Caller holds this monitor. {@code next} runs on a carrier after the socket is readable. */
        private void awaitReadable(long until, Runnable next, java.util.function.Consumer<Throwable> failed) {
            OresFuture<Integer> interest = http.vm().nioReadiness()
                    .watchKept(link.channel, SelectionKey.OP_READ, until);
            watch = interest;
            interest.whenCompleteRuntime((mask, failure) -> {
                if (interest.isCancelled()) return;
                if (failure == null) execute(next, () -> failed.accept(error("HTTP client closed")));
                else execute(() -> failed.accept(OresFuture.unwrap(failure)), () -> failed.accept(failure));
            });
        }
    }

    /** Owned response handle. Status and headers stay readable after the body has gone. */
    public static final class Response {
        private final Object owner;
        private final Head head;
        private final Stream stream;
        private boolean bodyTaken, closed;

        private Response(Object owner, Head head, Stream stream) {
            this.owner = owner;
            this.head = head;
            this.stream = stream;
        }

        private void requireOwner() { stream.requireOwner(owner); }
        public int status() { requireOwner(); return head.status; }
        public int headerCount() { requireOwner(); return head.count(); }
        public String headerNameAt(int index) { requireOwner(); return head.name(checked(index)); }
        public String headerValueAt(int index) { requireOwner(); return head.value(checked(index)); }

        private int checked(int index) {
            if (index < 0 || index >= head.count()) throw new IndexOutOfBoundsException("HTTP response header index");
            return index;
        }

        public List<String> headerValues(String name) {
            requireOwner();
            Objects.requireNonNull(name, "header name");
            List<String> values = new ArrayList<>(2);
            for (int i = 0; i < head.count(); i++) if (head.named(i, name)) values.add(head.value(i));
            return List.copyOf(values);
        }

        public Body takeBody() {
            requireOwner();
            if (closed) throw error("HTTP response is closed");
            if (bodyTaken) throw error("HTTP response body already taken");
            bodyTaken = true;
            return new Body(owner, stream);
        }

        /** The whole response, for {@code relay_response}. */
        Stream takeAll() {
            Stream taken = takeBody().stream;
            closed = true;
            return taken;
        }

        /** Idempotent. Also succeeds after the body was relayed. */
        public OresFuture<Object> closeAsync() {
            requireOwner();
            closed = true;
            stream.close();
            return OresFuture.completed(null);
        }
    }

    public static final class Body {
        private final Object owner;
        private final Stream stream;
        private boolean moved, closed;
        private Object reading;

        private Body(Object owner, Stream stream) { this.owner = owner; this.stream = stream; }

        /** Move the body into a relay. */
        Stream take() {
            stream.requireOwner(owner);
            if (moved || closed) throw error("HTTP response body already taken");
            if (reading != null) throw new IllegalStateException("await the pending HTTP body read first");
            moved = true;
            return stream;
        }

        public boolean closed() { stream.requireOwner(owner); return closed; }

        public OresFuture<Object> closeAsync() {
            stream.requireOwner(owner);
            closed = true;
            if (!moved) stream.close();
            return OresFuture.completed(null);
        }

        /** At most {@code maximum} bytes. An empty chunk means the body has ended. */
        public OresFuture<Object> readChunk(int maximum) { return read(maximum, ByteList::new); }

        public OresFuture<Object> readOwnedBytes(int maximum) { return read(maximum, OresBytes::fromDetached); }

        private OresFuture<Object> read(int maximum, java.util.function.Function<byte[], Object> view) {
            if (maximum < 1 || maximum > BUFFER_BYTES)
                throw new IllegalArgumentException("HttpClientBody.read_chunk max_bytes must be 1..65536");
            stream.requireOwner(owner);
            if (moved || closed) return OresFuture.failed(error("HTTP response body already taken"));
            OresFuture<Object> result = new OresFuture<>(stream::close);
            synchronized (stream) {
                if (reading != null) throw new IllegalStateException("only one pending HttpClientBody.read_chunk is permitted");
                reading = result;
                stream.interrupted = () -> pull(maximum, view, result);
            }
            if (ActorRuntime.inActorExecution()) ActorRuntime.currentActorRuntime().ownCurrentActorFuture(result);
            pull(maximum, view, result);
            return result;
        }

        private void pull(int maximum, java.util.function.Function<byte[], Object> view, OresFuture<Object> result) {
            byte[] bytes = null;
            Throwable failed = null;
            Link finished = null;
            synchronized (stream) {
                if (reading != result) return;
                try {
                    while (bytes == null) {
                        stream.requireLive();
                        if (stream.hasPayload()) {
                            bytes = new byte[Math.min(maximum, stream.buffer.remaining())];
                            stream.buffer.get(bytes);
                            stream.drained();
                        } else if (stream.complete) bytes = new byte[0];
                        else if (!stream.fill()) {
                            stream.awaitReadable(stream.deadline, () -> pull(maximum, view, result),
                                    failure -> stream.abort(guestError(failure, "HTTP origin body failed")));
                            return;
                        }
                    }
                    finished = stream.finishedLink();
                } catch (IOException | RuntimeException failure) { failed = guestError(failure, "HTTP origin body failed"); }
                reading = null;
                stream.interrupted = null;
            }
            if (finished != null) {
                stream.origin.active.remove(stream);
                stream.origin.release(finished, stream.reusable);
            }
            if (failed != null) { stream.abort(failed); result.failFromRuntime(failed); }
            else result.completeFromRuntime(view.apply(bytes));
        }
    }

    /** Unsigned octets as guest ints without one box per byte. */
    static final class ByteList extends AbstractList<Object> implements RandomAccess {
        private static final Long[] OCTETS = new Long[256];
        static { for (int i = 0; i < 256; i++) OCTETS[i] = (long) i; }
        private final byte[] bytes;
        ByteList(byte[] bytes) { this.bytes = bytes; }
        byte[] bytes() { return bytes; }
        @Override public Object get(int index) { return OCTETS[bytes[index] & 255]; }
        @Override public int size() { return bytes.length; }
    }

    // ---- relay ------------------------------------------------------------------------

    /** What the HTTP exchange does at each terminal point of a relay or tunnel. */
    interface ClientSide {
        void committed(int status) throws IOException;
        void finished();
        void failed(Throwable cause, boolean committed);
    }

    /**
     * Copy {@code body} to the client. With {@code copied} the origin's end-to-end
     * headers are sent too. Nothing is committed before the first body bytes, or
     * the end of the body, are here.
     */
    void relay(CarrierHttpServer.Exchange client, int status, Head copied, Stream body, long max, ClientSide side) {
        new Relay(client, status, copied, body, max, side).start();
    }

    private final class Relay {
        private final CarrierHttpServer.Exchange client;
        private final int status;
        private final Head copied;
        private final Stream body;
        private final long max;
        private final ClientSide side;
        private final ByteBuffer[] output = new ByteBuffer[3];
        private ByteBuffer scratch;
        private boolean writing, last, committed, chunked, bodyless, over;
        private long sent;

        Relay(CarrierHttpServer.Exchange client, int status, Head copied, Stream body, long max, ClientSide side) {
            this.client = client;
            this.status = status;
            this.copied = copied;
            this.body = body;
            this.max = max;
            this.side = side;
        }

        void start() {
            synchronized (body) { body.interrupted = () -> fail(body.failure); }
            client.onClose(() -> fail(error("HTTP client disconnected")));
            turn();
        }

        private void turn() {
            Runnable after = null;
            synchronized (body) {
                if (over) return;
                try { after = copy(); }
                catch (IOException | RuntimeException failure) {
                    Throwable cause = guestError(failure, "HTTP relay failed");
                    after = () -> fail(cause);
                }
            }
            if (after != null) after.run();
        }

        private Runnable copy() throws IOException {
            for (int round = 0; round < 16; round++) {
                if (writing) {
                    if (!client.relayWrite(output)) { client.relayWritable(this::turn); return null; }
                    writing = false;
                    body.buffer = consumed(body.buffer);
                    if (last) return succeed();
                }
                body.requireLive();
                if (!committed) {
                    long declared = body.head.declared;
                    boolean noBody = body.head.bodyless || client.withoutBody(status);
                    if (!noBody && !body.head.chunked && declared > max) throw error("HTTP origin body exceeds its relay limit");
                    if (noBody) { commit(ByteBuffer.allocate(0), true); continue; }
                }
                if (!body.hasPayload() && !body.complete) {
                    if (!body.fill()) { awaitOrigin(); return null; }
                    if (!body.hasPayload() && !body.complete) continue;
                }
                // The origin connection can serve another request while this client drains.
                Link finished = body.finishedLink();
                if (finished != null) body.origin.release(finished, body.reusable);
                ByteBuffer payload = body.buffer == null ? ByteBuffer.allocate(0) : body.buffer;
                sent += payload.remaining();
                if (sent > max) throw error("HTTP origin body exceeds its relay limit");
                if (!committed) commit(payload, false);
                else frame(null, payload);
            }
            return () -> client.submit(this::turn, () -> fail(error("HTTP client closed")));
        }

        private static ByteBuffer consumed(ByteBuffer buffer) {
            if (buffer != null) Buffers.give(buffer);
            return null;
        }

        private void commit(ByteBuffer payload, boolean noBody) throws IOException {
            bodyless = noBody;
            long declared = body.head.chunked ? -1 : body.head.declared;
            side.committed(status);
            committed = true;
            byte[] head = client.relayHead(status, declared, noBody, copied);
            chunked = !noBody && declared < 0 && client.relayChunks();
            frame(head, payload);
        }

        /** Queue one write: an optional head, then this payload with its chunk framing. */
        private void frame(byte[] head, ByteBuffer payload) {
            last = bodyless || body.complete;
            int size = payload.remaining();
            byte[] before = head, after = null;
            if (chunked) {
                if (size > 0) {
                    byte[] line = ascii(Integer.toHexString(size) + "\r\n");
                    before = head == null ? line : join(head, line);
                    after = last ? CHUNK_END : CRLF;
                } else if (last) after = LAST_CHUNK;
            }
            Arrays.fill(output, null);
            int extra = (before == null ? 0 : before.length) + (after == null ? 0 : after.length);
            if (size <= COPY_BELOW && size + extra <= BUFFER_BYTES) {
                if (scratch == null) scratch = Buffers.take();
                scratch.clear();
                if (before != null) scratch.put(before);
                scratch.put(payload);
                if (after != null) scratch.put(after);
                output[0] = scratch.flip();
            } else {
                int at = 0;
                if (before != null) output[at++] = ByteBuffer.wrap(before);
                output[at++] = payload;
                if (after != null) output[at] = ByteBuffer.wrap(after);
            }
            writing = true;
        }

        private static byte[] join(byte[] first, byte[] second) {
            byte[] joined = Arrays.copyOf(first, first.length + second.length);
            System.arraycopy(second, 0, joined, first.length, second.length);
            return joined;
        }

        private void awaitOrigin() {
            // Wake now and then to notice a client that left while the origin is silent.
            long probe = System.nanoTime() + CLIENT_PROBE_NANOS;
            long until = body.deadline - probe < 0 ? body.deadline : probe;
            body.awaitReadable(until, this::turn, failure -> {
                if (failure instanceof InterruptedByTimeoutException && System.nanoTime() - body.deadline < 0) {
                    if (client.relayClientGone()) fail(error("HTTP client disconnected"));
                    else turn();
                } else fail(guestError(failure, "HTTP origin body failed"));
            });
        }

        private Runnable succeed() {
            over = true;
            body.interrupted = null;
            release();
            return () -> {
                // Returns a finished connection to its pool and retires any other.
                body.close();
                side.finished();
            };
        }

        private void release() {
            if (scratch != null) { Buffers.give(scratch); scratch = null; }
            Arrays.fill(output, null);
        }

        private void fail(Throwable cause) {
            boolean wire;
            synchronized (body) {
                if (over) return;
                over = true;
                body.interrupted = null;
                // A partly relayed body can never leave a reusable origin connection.
                if (!body.released) body.reusable = false;
                wire = committed;
                release();
            }
            body.close();
            side.failed(cause == null ? error("HTTP relay failed") : cause, wire);
        }
    }

    // ---- tunnel -----------------------------------------------------------------------

    void tunnel(CarrierHttpServer.Exchange client, String authority, long idleMs, long connectNanos, ClientSide side) {
        String endpoint = endpoint(authority);
        if (endpoint == null) throw error("invalid CONNECT authority");
        if (idleMs < 1 || idleMs > 86_400_000) throw error("invalid tunnel idle timeout");
        permit(endpoint, "http.tunnel");
        Tunnel tunnel = new Tunnel(client, endpoint, TimeUnit.MILLISECONDS.toNanos(idleMs), connectNanos, side);
        tunnels.add(tunnel);
        client.onClose(() -> tunnel.fail(error("HTTP client disconnected")));
        tunnel.connect();
    }

    private final class Tunnel {
        private final CarrierHttpServer.Exchange client;
        private final InetSocketAddress address;
        private final long idleNanos, connectBy;
        private final ClientSide side;
        private SocketChannel origin;
        private boolean connecting, established, over;
        private volatile long activity;
        private int ended;
        private final List<OresFuture<Integer>> watches = new ArrayList<>(2);

        Tunnel(CarrierHttpServer.Exchange client, String endpoint, long idleNanos, long connectNanos, ClientSide side) {
            this.client = client;
            this.address = address(endpoint);
            this.idleNanos = idleNanos;
            this.connectBy = System.nanoTime() + connectNanos;
            this.side = side;
        }

        private void guarded(Step step) {
            Runnable after;
            synchronized (this) {
                if (over) return;
                try { after = step.run(); }
                catch (IOException | RuntimeException failure) {
                    Throwable cause = guestError(failure, established ? "tunnel failed" : "tunnel connect failed");
                    after = () -> fail(cause);
                }
            }
            if (after != null) after.run();
        }

        private void await(SocketChannel channel, int operation, Step next) {
            long until = established ? activity + idleNanos : connectBy;
            OresFuture<Integer> interest = http.vm().nioReadiness().watchKept(channel, operation, until);
            watches.removeIf(OresFuture::isDone);
            watches.add(interest);
            interest.whenCompleteRuntime((mask, failure) -> {
                if (interest.isCancelled()) return;
                Throwable cause = failure == null ? null : OresFuture.unwrap(failure);
                boolean late = cause instanceof InterruptedByTimeoutException;
                // The other direction may have moved bytes since this watch was armed.
                boolean stillActive = late && established && System.nanoTime() - activity < idleNanos;
                Step resumed = cause == null || stillActive ? next : () -> {
                    if (late && established) throw error("tunnel idle timeout");
                    throw cause instanceof IOException io ? io : new IOException(cause);
                };
                execute(() -> guarded(resumed), () -> fail(error("HTTP client closed")));
            });
        }

        void connect() { guarded(this::connecting); }

        private Runnable connecting() throws IOException {
            boolean ready;
            if (!connecting) {
                connecting = true;
                origin = SocketChannel.open();
                origin.configureBlocking(false);
                origin.setOption(StandardSocketOptions.TCP_NODELAY, true);
                ready = origin.connect(address);
            } else ready = origin.finishConnect();
            if (!ready) { await(origin, SelectionKey.OP_CONNECT, this::connecting); return null; }
            side.committed(200);
            established = true;
            activity = System.nanoTime();
            ByteBuffer early = Buffers.take();
            client.tunnelSurplus(early);
            early.flip();
            ByteBuffer accepted = Buffers.take();
            accepted.put(ascii("HTTP/1.1 200 Connection Established\r\n\r\n")).flip();
            client.tunnelStarted();
            SocketChannel downstream = client.channel();
            Pump up = new Pump(downstream, origin, early), down = new Pump(origin, downstream, accepted);
            Runnable first = up.copy();
            Runnable second = down.copy();
            return () -> {
                if (first != null) first.run();
                if (second != null) second.run();
            };
        }

        private final class Pump {
            private final SocketChannel from, to;
            private ByteBuffer buffer;
            Pump(SocketChannel from, SocketChannel to, ByteBuffer pending) {
                this.from = from; this.to = to; this.buffer = pending;
            }

            Runnable copy() throws IOException {
                for (int round = 0; round < 16; round++) {
                    if (buffer != null && buffer.hasRemaining()) {
                        if (to.write(buffer) > 0) activity = System.nanoTime();
                        if (buffer.hasRemaining()) { await(to, SelectionKey.OP_WRITE, this::copy); return null; }
                    }
                    if (buffer == null) buffer = Buffers.take();
                    int count = from.read(buffer.clear());
                    buffer.flip();
                    if (count > 0) { activity = System.nanoTime(); continue; }
                    Buffers.give(buffer);
                    buffer = null;
                    if (count == 0) { await(from, SelectionKey.OP_READ, this::copy); return null; }
                    to.shutdownOutput();
                    return ++ended == 2 ? Tunnel.this::succeed : null;
                }
                return () -> execute(() -> guarded(this::copy), () -> fail(error("HTTP client closed")));
            }
        }

        private boolean retire() {
            synchronized (this) {
                if (over) return false;
                over = true;
                for (OresFuture<Integer> watch : watches) watch.cancelFromRuntime();
                if (origin != null) closeKept(origin);
            }
            tunnels.remove(this);
            return true;
        }

        private void succeed() { if (retire()) side.finished(); }

        void fail(Throwable cause) {
            boolean wire = established;
            if (retire()) side.failed(cause, wire);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        for (Origin origin : origins.values()) origin.close();
        for (Tunnel tunnel : List.copyOf(tunnels)) tunnel.fail(error("HTTP client closed"));
    }

    private void checkOwner(Object owner) {
        if (!owner.equals(http.exchangeOwner()))
            throw new SecurityException("HTTP client capability belongs to another execution domain");
    }
}
