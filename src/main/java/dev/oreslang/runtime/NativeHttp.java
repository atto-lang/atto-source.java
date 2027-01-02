package dev.oreslang.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** HTTP/1.1 transport. Guest code sees revocable exchange capabilities, never sockets. */
public final class NativeHttp implements AutoCloseable {
    private final OresContext context;
    private final ActorRuntime actorRuntime;
    private final RuntimePermissions compiledPermissions;
    private final OresScheduler compiledRoot;
    private final OresVM compiledVm;
    private final Object hostOwner;
    private final Set<Server> servers = ConcurrentHashMap.newKeySet();
    private final Map<String, Exchange> transfers = new ConcurrentHashMap<>();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    // Source-compiled guests borrow the VM carrier timer wheel; only the
    // standalone loopback host fixture has no VM.
    private final OresTimers localTimers;
    private volatile boolean closed;
    private static final long CARRIER_POLL_MILLIS = 2;
    private final Set<Handler> pools = ConcurrentHashMap.newKeySet();

    public NativeHttp(OresContext context) {
        // OresContext constructs NativeHttp as a field initializer, before its
        // ActorRuntime is assigned. Resolve that runtime lazily on use.
        this(Objects.requireNonNull(context), null, null, null);
    }

    /**
     * Trusted package-private loopback-only fixture. Never expose this entry
     * to Oreslang guest code or general network binding.
     */
    NativeHttp(ActorRuntime testRuntime) {
        this(null, Objects.requireNonNull(testRuntime), null, null);
    }

    /** Trusted source-compiled process root, with immutable directional
     * listener grants supplied by its launcher. No Truffle context needed. */
    NativeHttp(ActorRuntime actors, RuntimePermissions permissions, OresVM vm) {
        this(null, Objects.requireNonNull(actors), Objects.requireNonNull(permissions),
                Objects.requireNonNull(vm));
    }

    private NativeHttp(OresContext context, ActorRuntime actorRuntime,
                       RuntimePermissions compiledPermissions, OresVM compiledVm) {
        this.context = context;
        this.compiledPermissions = compiledPermissions;
        this.compiledVm = compiledVm;
        this.compiledRoot = compiledVm == null ? null : compiledVm.rootScheduler();
        this.actorRuntime = context == null ? Objects.requireNonNull(actorRuntime) : null;
        this.hostOwner = context == null ? new Object() : context;
        localTimers = context != null ? null : compiledVm != null
                ? new OresTimers(compiledVm.nioReadiness()) : new OresTimers();
    }

    /** A draining listener still serves the requests it has accepted; a closed one does not. */
    static boolean mayBeginDispatch(boolean runtimeClosed, boolean listenerForceClosed) {
        return !runtimeClosed && !listenerForceClosed;
    }

    /** A request keeps its admission permit until its socket, hand-off and own actor are all finished. */
    static boolean canRetireRequest(boolean transportClosed, boolean dispatchInProgress,
                                    boolean ownedActorExited) {
        return transportClosed && !dispatchInProgress && ownedActorExited;
    }

    /** Workers are inspected only after the last request has finished publishing its completion. */
    static boolean readyForCarrierBarrier(boolean transportStopped, boolean noActiveRequest,
                                          int releasesInProgress) {
        return transportStopped && noActiveRequest && releasesInProgress == 0;
    }

    static boolean claimForcedClose(AtomicBoolean claimed) {
        return claimed.compareAndSet(false, true);
    }

    /** Future listeners run synchronously and may call back into the listener. */
    static void publishOutsideMonitor(Object lock, OresFuture<Object> future, Object value) {
        requireOutsideMonitor(lock);
        if (future != null) future.completeFromRuntime(value);
    }

    static void failOutsideMonitor(Object lock, OresFuture<Object> future, Throwable failure) {
        requireOutsideMonitor(lock);
        if (future != null) future.failFromRuntime(failure);
    }

    private static void requireOutsideMonitor(Object lock) {
        if (Thread.holdsLock(lock))
            throw new IllegalStateException("HTTP callback under listener monitor");
    }

    /** Lazily resolve production ActorRuntime after OresContext initialization. */
    private ActorRuntime actors() {
        return Objects.requireNonNull(context == null ? actorRuntime : context.actors(),
                "NativeHttp actor runtime not initialized");
    }

    private final OriginClient origins = new OriginClient(this);
    private volatile RuntimePermissions compiledConnect;

    /** Pooled origin connections of this runtime, for {@code client.*} and the proxy operations. */
    public OriginClient origins() { return origins; }

    /** Outbound grants of a compiled program. They are separate from its listener grants. */
    void grantConnect(RuntimePermissions permissions) { compiledConnect = permissions; }

    void requireConnect(String endpoint, String api) {
        if (context != null) context.requirePermission(RuntimePermissions.Permission.NET, endpoint, api);
        else if (compiledConnect != null) compiledConnect.require(RuntimePermissions.Permission.NET, endpoint, api);
        else throw new SecurityException(api + " requires an outbound grant");
    }

    Object exchangeOwner() { return owner(); }

    /** Called with every new worker pool, by the thread that makes it. Must not block. */
    volatile java.util.function.Consumer<Handler> poolOpened;

    OresVM vm() { return context == null ? compiledVm : context.vm(); }

    /**
     * Run host bookkeeping off the thread that reported an event. That thread
     * may hold actor locks. Uses a VM transport turn; the I/O executor is only
     * for host fixtures without a VM and for a VM that is already closing.
     */
    private void hostTurn(Runnable task) {
        OresVM vm = vm();
        if (vm == null) { HttpResponseCleanupDispatcher.dispatch(io, task); return; }
        var turn = new LocalityCarrierPool.DiscardableTurn() {
            @Override public void run() { task.run(); }
            @Override public void discard() { HttpResponseCleanupDispatcher.dispatch(io, task); }
        };
        try { vm.executeTransport(turn); }
        catch (RejectedExecutionException closing) { turn.discard(); }
    }

    private OresFuture<Void> afterMillis(long millis) {
        long delay = TimeUnit.MILLISECONDS.toNanos(millis);
        try {
            OresVM vm = vm();
            return vm == null ? localTimers.afterNanos(delay) : vm.nioReadiness().afterNanos(delay);
        } catch (RuntimeException closing) { return OresFuture.failed(closing); }
    }

    /** Look again shortly, or report that the runtime can no longer wait. */
    private void pollAgain(Runnable check, java.util.function.Consumer<Throwable> closing) {
        afterMillis(CARRIER_POLL_MILLIS).whenCompleteRuntime((ignored, failure) -> {
            if (failure == null) hostTurn(check);
            else closing.accept(OresFuture.unwrap(failure));
        });
    }

    /** The actor has finished, its teardown has returned, and no carrier still runs its code. */
    boolean physicallyRetired(ActorRuntime.ActorRef<?> actor) {
        return actor.done().isDone() && actors().httpCarrierQuiescent(actor) && actor.retired();
    }

    /** Compiler-only sleep step, revoked by the originating task runner on cancellation/STOP. */
    public <T> OresScheduler.Step<T> actorSleep(long millis) {
        if (compiledRoot == null || ActorRuntime.currentActorRuntime() != actors()
                || !ActorRuntime.inActorExecution() || OresScheduler.currentExecutionContext() == null)
            throw new SecurityException("compiled sleep requires its authenticated actor scheduler");
        if (millis < 0 || millis > 86_400_000L)
            throw new IllegalArgumentException("sleep milliseconds must be 0..86400000");
        return OresScheduler.sleepNanos(localTimers, TimeUnit.MILLISECONDS.toNanos(millis));
    }

    public Server listen(String host, int port, int capacity, int bodyLimit, int deadlineMillis) {
        return listen(host, port, capacity, bodyLimit, deadlineMillis, false);
    }

    /** Like {@link #listen}, and also admits absolute-form and CONNECT targets. */
    public Server listenProxy(String host, int port, int capacity, int bodyLimit, int deadlineMillis) {
        if (vm() == null) throw new IllegalStateException("a proxy listener requires a VM");
        return listen(host, port, capacity, bodyLimit, deadlineMillis, true);
    }

    private synchronized Server listen(String host, int port, int capacity, int bodyLimit,
                                       int deadlineMillis, boolean proxy) {
        long perf = CorePerf.start();
        if (closed) throw new IllegalStateException("HTTP runtime closed");
        if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP listeners belong to the supervisor");
        if (host == null || host.isBlank() || port < 0 || port > 65535
                || capacity < 1 || capacity > 65536 || bodyLimit < 1 || bodyLimit > 64 * 1024 * 1024
                || deadlineMillis < 1) throw new IllegalArgumentException("invalid HTTP listener limits");
        if (compiledRoot != null) {
            if (OresScheduler.current() != compiledRoot)
                throw new SecurityException("compiled HTTP listener requires its authenticated root scheduler");
            if (!host.equals("127.0.0.1") && !host.equals("::1"))
                throw new SecurityException("compiled listener supports numeric loopback addresses");
            String resource = host.contains(":") ? "[" + host + "]:" + port : host + ":" + port;
            compiledPermissions.require(RuntimePermissions.Permission.NET, resource, "compiled http.listen");
        } else if (context == null) {
            if (!host.equals("127.0.0.1") && !host.equals("::1"))
                throw new SecurityException("test-only NativeHttp must bind loopback literal");
        } else {
            context.requirePermission(RuntimePermissions.Permission.NET,
                    host.toLowerCase(Locale.ROOT) + ":" + port, "http.listen");
        }
        try {
            Server server = new Server(new InetSocketAddress(host, port), capacity, bodyLimit, deadlineMillis, proxy);
            servers.add(server);
            if (server.carrier != null) server.carrier.start();
            else server.transport.start();
            CorePerf.end(CorePerf.HTTP_LISTEN, perf);
            if (CoreDebug.enabled()) {
                CoreDebug.event(CoreDebug.HTTP_LISTENER_READY, server.port());
            }
            return server;
        } catch (IOException e) { throw new IllegalStateException("HTTP listen failed", e); }
    }

    // JDK HTTP server limits are JVM-wide and read on its first initialization.
    // Embedders that initialize it earlier must configure these themselves.
    /** Validate the decoded HTTP header collection before a guest sees the request.
     * JDK parser byte limits apply separately before this method is reached.
     * This additional per-field limit rejects oversized-but-otherwise-valid
     * requests that the JDK's aggregate 32 KiB maximum would permit.
     */
    static void validateHeadersForAdmission(
            com.sun.net.httpserver.Headers headers, String protocol, int bodyLimit) {
        List<String> hosts = headers.get("Host");
        if (("HTTP/1.1".equalsIgnoreCase(protocol) && hosts == null)
                || (hosts != null && (hosts.size() != 1 || !validHostValue(hosts.get(0))))) {
            // Host is required for HTTP/1.1 and, whenever present, must not
            // permit duplicate or ambiguous routing targets.
            throw new IllegalArgumentException("invalid Host header");
        }
        List<String> lengths = headers.get("Content-Length");
        List<String> transfers = headers.get("Transfer-Encoding");
        if (lengths != null && (lengths.size() != 1 || lengths.get(0) == null
                || !lengths.get(0).matches("[0-9]+"))) {
            throw new IllegalArgumentException("ambiguous Content-Length");
        }
        if (transfers != null && (lengths != null || transfers.size() != 1
                || transfers.get(0) == null
                || !"chunked".equalsIgnoreCase(transfers.get(0).trim())
                || !"HTTP/1.1".equalsIgnoreCase(protocol))) {
            // Do not let different HTTP parsers disagree on body framing.
            throw new IllegalArgumentException("ambiguous Transfer-Encoding");
        }
        int size = 0;
        for (var entry : headers.entrySet()) {
            String name = entry.getKey();
            size += name.length();
            for (String value : entry.getValue()) {
                if (value == null || name.length() + value.length() > 8192) {
                    throw new IllegalArgumentException("HTTP header field too large");
                }
                size += value.length();
            }
        }
        if (size > 32768 || headers.size() > 100) {
            throw new IllegalArgumentException("headers too large");
        }
        if (lengths != null) {
            long parsed = Long.parseLong(lengths.get(0));
            if (parsed > bodyLimit) throw new RequestBodyTooLargeException();
        }
    }

    /**
     * A Host value is a single authority, not merely an ASCII string.
     * Do not resolve DNS names or silently accept malformed ports, multiple
     * colons, zones or request-target delimiters before guest dispatch.
     */
    static boolean validHostValue(String host) {
        if (host == null || host.isEmpty() || host.length() > 255) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '/' || c == '\\'
                    || c == '?' || c == '#' || c == '@' || c == ','
                    || c == '%') return false;
        }
        String port = null;
        if (host.charAt(0) == '[') {
            int close = host.indexOf(']');
            if (close < 2 || host.indexOf('[', 1) >= 0
                    || host.indexOf(']', close + 1) >= 0
                    || !validIpv6Literal(host.substring(1, close))) return false;
            if (close + 1 < host.length()) {
                if (host.charAt(close + 1) != ':') return false;
                port = host.substring(close + 2);
            }
        } else {
            if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) return false;
            int colon = host.indexOf(':');
            String name = host;
            if (colon >= 0) {
                if (host.indexOf(':', colon + 1) >= 0) return false;
                name = host.substring(0, colon);
                port = host.substring(colon + 1);
            }
            if (name.isEmpty() || name.startsWith(".") || name.contains("..")) return false;
            // Conservative ASCII reg-name policy. Avoid ambiguity between
            // downstream URI, proxy and JDK host parsers.
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '-'
                        || c == '_' || c == '~')) return false;
            }
            // Numeric-only reg-names are ambiguous: some host resolvers
            // interpret short, integer or octal IPv4 forms differently.
            // Only a canonical four-octet decimal IPv4 literal is admitted.
            boolean numericAddress = true;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c != '.' && (c < '0' || c > '9')) {
                    numericAddress = false;
                    break;
                }
            }
            if (numericAddress && !validIpv4Tail(name)) return false;
        }
        if (port == null) return true;
        if (port.isEmpty() || port.length() > 5) return false;
        int number = 0;
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') return false;
            number = number * 10 + (c - '0');
        }
        return number <= 65535;
    }

    /** Validate an IPv6 address literal without DNS, I/O or zone identifiers. */
    private static boolean validIpv6Literal(String value) {
        if (value.isEmpty() || value.length() > 45 || !value.contains(":")
                || value.contains(":::")) return false;
        int compression = value.indexOf("::");
        if (compression >= 0 && value.indexOf("::", compression + 2) >= 0) return false;
        if (compression < 0 && (value.startsWith(":") || value.endsWith(":")))
            return false;
        String left = compression < 0 ? value : value.substring(0, compression);
        String right = compression < 0 ? "" : value.substring(compression + 2);
        if (compression >= 0 && (left.endsWith(":") || right.startsWith(":")))
            return false;
        String segments = compression < 0 ? value :
                left.isEmpty() ? right : right.isEmpty() ? left : left + ":" + right;
        String[] groups = segments.isEmpty() ? new String[0] : segments.split(":", -1);
        int count = 0;
        for (int i = 0; i < groups.length; i++) {
            String group = groups[i];
            if (group.indexOf('.') >= 0) {
                if (i != groups.length - 1 || !validIpv4Tail(group)) return false;
                count += 2;
            } else {
                if (group.isEmpty() || group.length() > 4) return false;
                for (int j = 0; j < group.length(); j++) {
                    char c = group.charAt(j);
                    if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                            || (c >= 'A' && c <= 'F'))) return false;
                }
                count++;
            }
        }
        return compression < 0 ? count == 8 : count < 8;
    }

    private static boolean validIpv4Tail(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3
                    || (part.length() > 1 && part.charAt(0) == '0')) return false;
            int octet = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') return false;
                octet = octet * 10 + c - '0';
            }
            if (octet > 255) return false;
        }
        return true;
    }

    /** Dedicated transport-owned quota marker: never classify by message text. */
    static final class RequestBodyTooLargeException extends IllegalArgumentException {
        RequestBodyTooLargeException() { super("body too large"); }
    }

    /** An invalid request-body framing stream is a client error, not HTTP 500.
     * Keep response-side I/O failures as server errors, and preserve 413 limits.
     */
    static int operationFailureStatus(Throwable failure, boolean requestBodyRead) {
        if (requestBodyRead && failure instanceof RequestBodyTooLargeException) return 413;
        if (requestBodyRead && failure instanceof IOException) return 400;
        // Strict UTF-8 decoding in bodyText() wraps CharacterCodingException.
        // This is malformed client payload, not an internal server error.
        // Both the request-body boundary and the decoder's typed cause must
        // match, so unrelated handler failures cannot masquerade as HTTP 400.
        if (requestBodyRead && failure instanceof IllegalArgumentException
                && "invalid UTF-8".equals(failure.getMessage())
                && failure.getCause() instanceof CharacterCodingException) return 400;
        return 500;
    }

    private static void configureTransportDefaults() {
        Map.of("jdk.httpserver.maxConnections", "1024",
               "sun.net.httpserver.maxReqHeaders", "100",
               "sun.net.httpserver.maxReqHeaderSize", "32768",
               "sun.net.httpserver.maxReqTime", "15",
               "sun.net.httpserver.maxRspTime", "30",
               "sun.net.httpserver.drainAmount", "1",
               "sun.net.httpserver.nodelay", "true").forEach((key, value) -> System.getProperties().putIfAbsent(key, value));
    }

    public Handler handler(ActorRuntime.ActorCodeExecutor code, String type, ActorRuntime.ActorKind kind) {
        if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP handlers are registered by the supervisor");
        if (kind == ActorRuntime.ActorKind.UNTRUSTED) throw new SecurityException("untrusted HTTP handlers are not supported");
        return new Handler(code, type, kind, code.servesUnaryHttp(type), type, "local-default", 0);
    }

    /**
     * Extract one strict v00 W3C parent at the HTTP admission boundary.
     * Multiple/malformed/untrusted headers are not followed as parents.
     * A new recording root is created only in explicitly enabled contexts.
     * This is context propagation only; SERVER span export is not implemented.
     */
    static TraceParent admittedServerTraceContext(
            List<String> incoming, boolean tracingEnabled) {
        if (!tracingEnabled) return null;
        if (incoming != null && incoming.size() == 1) {
            Optional<TraceParent> remote = TraceParent.parse(incoming.getFirst());
            if (remote.isPresent()) return remote.orElseThrow().newChild();
        }
        return TraceParent.newRoot(true);
    }

    /**
     * Run one supervisor-side mailbox send under the admitted request trace
     * context. Dispatch executes on a supervisor/host turn: never borrow a
     * possibly stale carrier thread-local context or transfer a live Span.
     */
    private static void sendWithRequestTraceContext(Exchange exchange, Runnable send) {
        TraceParent requestContext = exchange.state.traceParent;
        if (requestContext == null) {
            send.run();
            return;
        }
        TaskContext previous = TaskContext.install(null);
        try {
            TaskContext.pushTraceParent(requestContext);
            send.run();
        } finally {
            TaskContext.install(previous);
        }
    }

    /** Result of {@link Handler#upgrade}. {@code failure} is null when every live worker switched. */
    public record PoolUpgrade(int upgraded, ActorUpgrade.Result failure) { }

    /** Supervisor-owned code registration and optional bounded reusable worker pool. */
    public final class Handler {
        private volatile ActorRuntime.ActorCodeExecutor code;
        private final String type;
        private final ActorRuntime.ActorKind kind;
        private final boolean unary;
        private final String binding;
        private final String authorityClass;
        private final long scopeGeneration;
        private Handler(ActorRuntime.ActorCodeExecutor code, String type, ActorRuntime.ActorKind kind,
                        boolean unary, String binding, String authorityClass, long scopeGeneration) {
            this.code = code;
            this.type = type;
            this.kind = kind;
            this.unary = unary;
            this.binding = receiptLabel(binding, "binding");
            this.authorityClass = receiptLabel(authorityClass, "authority class");
            if (scopeGeneration < 0)
                throw new IllegalArgumentException("HTTP dispatch receipt scope generation cannot be negative");
            this.scopeGeneration = scopeGeneration;
        }
        // Each listener has its own worker slots, so stopping one listener never
        // stops a worker that serves another. Workers warmed before any request
        // sit under this handler itself until the first listener adopts them.
        private HttpPooledWorkerListenerSlots<Object, Worker> listenerSlots;
        // Every worker generation, also one that left its slot, until its carrier exits.
        private final HttpPooledWorkerGenerationRegistry<Worker> generations =
                new HttpPooledWorkerGenerationRegistry<>();
        private boolean upgrading;
        private Worker draining;
        /** A deploy target owns the code of this pool. */
        private boolean operated;
        private volatile java.util.function.BiConsumer<SharedCodeImageStore.CodeImage, Boolean> outcomes;
        private volatile boolean poolDiscarded;
        private boolean poolDrainRequested;
        NativeHttp ownerHttp() { return NativeHttp.this; }
        private long created, reused, dispatchSequence;
        public boolean isolated() { return kind == ActorRuntime.ActorKind.PRIVATE; }
        private void supervisor() {
            if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP pools belong to the supervisor");
        }
        /**
         * Bind an application-level service identity and authority class into
         * every handler dispatch receipt. These labels are authenticated
         * transport metadata, not permission grants: they cannot widen the
         * actor's runtime capabilities.
         */
        public Handler scoped(String binding, String authorityClass, long scopeGeneration) {
            supervisor();
            if (listenerSlots != null) throw new IllegalStateException("scope must be configured before pooled");
            if (scopeGeneration <= 0)
                throw new IllegalArgumentException("scoped HTTP dispatch requires a positive generation");
            return new Handler(code, type, kind, unary, binding, authorityClass, scopeGeneration);
        }
        public Handler pooled(int size) {
            supervisor();
            if (size < 1 || size > 4096) throw new IllegalArgumentException("HTTP pool size must be 1..4096");
            Handler pool = new Handler(code, type, kind, unary, binding, authorityClass, scopeGeneration);
            pool.listenerSlots = new HttpPooledWorkerListenerSlots<>(size);
            synchronized (NativeHttp.this) {
                if (closed) throw new IllegalStateException("HTTP runtime closed");
                pools.add(pool);
            }
            if (poolOpened != null) poolOpened.accept(pool); // it has no workers yet
            return pool;
        }
        public synchronized long created() { supervisor(); return created; }
        public synchronized long reused() { supervisor(); return reused; }
        /** True only for worker pools which can be warmed before routing publication. */
        public boolean pooled() { return listenerSlots != null; }

        /** Nonblocking health snapshot for the supervisor publication boundary. */
        boolean readyNow() {
            supervisor();
            synchronized (this) {
                if (listenerSlots == null || poolDiscarded || NativeHttp.this.closed) return false;
                List<Worker> warmed = listenerSlots.workers(this);
                if (warmed.isEmpty()) return false;
                for (Worker instance : warmed) {
                    if (instance == null || !instance.requests.isEmpty()
                            || !instance.actor.ready().isDone()
                            || instance.actor.ready().isCompletedExceptionally()
                            || !actors().isAlive(instance.actor)) return false;
                }
                return true;
            }
        }

        /**
         * Prestart each pooled worker and verify its actual actor ready receipt.
         * A failed startup cannot certify a candidate for routing publication.
         * The returned Future is host-owned; no carrier thread is parked.
         */
        public OresFuture<Void> warmup() {
            supervisor();
            if (listenerSlots == null) throw new IllegalStateException("rolling handler must be pooled");
            final java.util.List<Worker> prepared = new java.util.ArrayList<>();
            synchronized (this) {
                for (int index = 0; index < listenerSlots.size(); index++) {
                    // worker() round-robins through each slot, reusing healthy ones.
                    Worker instance = worker(null);
                    instance.admission.release();
                    prepared.add(instance);
                }
            }
            OresFuture<Void> receipt = new OresFuture<>();
            java.util.concurrent.atomic.AtomicInteger pending =
                    new java.util.concurrent.atomic.AtomicInteger(prepared.size());
            for (Worker instance : prepared) {
                instance.actor.ready().whenCompleteRuntime((ignored, failure) -> {
                    if (failure != null || !actors().isAlive(instance.actor)) {
                        receipt.failFromRuntime(failure == null
                                ? new IllegalStateException("warmed worker exited")
                                : OresFuture.unwrap(failure));
                    } else if (pending.decrementAndGet() == 0) {
                        receipt.completeFromRuntime(null);
                    }
                });
            }
            return receipt;
        }

        /**
         * Move a running pool to {@code next}, one worker at a time. Workers
         * keep their state, requests in progress finish on the old code, and
         * new requests go to the other workers meanwhile. A worker that
         * restarts after the first switch starts on the new code.
         *
         * <p>Stops at the first worker that rolls back. Workers already
         * switched stay switched; calling this again continues with the rest.
         * Incompatible code is refused before any worker changes.</p>
         *
         * @param drainDeadline how long one worker may take to finish its requests
         */
        public OresFuture<PoolUpgrade> upgrade(ActorRuntime.ActorCodeExecutor next, java.time.Duration drainDeadline) {
            supervisor();
            ActorUpgrade<Object> plan = ActorUpgrade.source_checkpoint(next).drain_deadline(drainDeadline);
            synchronized (this) {
                if (listenerSlots == null) throw new IllegalStateException("only a pooled HTTP handler can be upgraded");
                if (poolDiscarded || NativeHttp.this.closed)
                    throw new RejectedExecutionException("HTTP worker pool discarded or transport closed");
                if (operated) throw new IllegalStateException("HTTP worker pool is upgraded through its deploy target");
                if (upgrading) throw new IllegalStateException("HTTP worker pool already has an upgrade in progress");
                String mismatch = code.upgradeIdentity(type).incompatibilityWith(next.upgradeIdentity(type));
                if (mismatch != null)
                    throw new IllegalArgumentException("HTTP pool upgrade of " + type + " changes its " + mismatch);
                upgrading = true;
            }
            OresFuture<PoolUpgrade> receipt = new OresFuture<>();
            upgradeNext(next, plan, Collections.newSetFromMap(new java.util.IdentityHashMap<>()), 0, receipt);
            return receipt;
        }

        /** One step. {@code seen} holds the workers already handled, so a dying one is not retried forever. */
        private void upgradeNext(ActorRuntime.ActorCodeExecutor next, ActorUpgrade<Object> plan,
                Set<Worker> seen, int upgraded, OresFuture<PoolUpgrade> receipt) {
            Worker worker = null;
            synchronized (this) {
                // Every live worker of every listener; one that is stopping keeps its code.
                for (Worker candidate : generations.snapshot()) {
                    if (candidate.code != next && !candidate.actor.done().isDone()
                            && !candidate.admission.sealed() && seen.add(candidate)) {
                        worker = candidate;
                        break;
                    }
                }
                draining = worker;
                if (worker == null) { code = next; upgrading = false; }
            }
            if (worker == null) {
                receipt.completeFromRuntime(new PoolUpgrade(upgraded, null));
                return;
            }
            Worker current = worker;
            OresFuture<ActorUpgrade.Result> switched;
            try {
                switched = actors().upgrade(current.actor, plan);
            } catch (RuntimeException | Error failure) {
                settleWorker(next, plan, seen, upgraded, receipt, current, null, failure);
                return;
            }
            switched.whenCompleteRuntime((result, failure) ->
                    settleWorker(next, plan, seen, upgraded, receipt, current, result, failure));
        }

        private void settleWorker(ActorRuntime.ActorCodeExecutor next, ActorUpgrade<Object> plan, Set<Worker> seen,
                int upgraded, OresFuture<PoolUpgrade> receipt, Worker worker, ActorUpgrade.Result result, Throwable failure) {
            boolean committed = result != null && result.outcome() == ActorUpgrade.Outcome.COMMITTED;
            // A worker that ended, or whose listener is stopping it, is not a failed upgrade.
            boolean ended = worker.admission.sealed() || (result != null
                    ? result.outcome() == ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED
                    : !actors().isAlive(worker.actor));
            synchronized (this) {
                draining = null;
                if (committed) { worker.code = next; code = next; }
                else if (!ended) upgrading = false;
            }
            if (committed || ended) {
                // This may be the worker's own turn, where a supervisor action is
                // refused. The hop also keeps a large pool from recursing.
                ActorUpgrade.TIMERS.execute(() ->
                        upgradeNext(next, plan, seen, committed ? upgraded + 1 : upgraded, receipt));
            } else if (failure != null) receipt.failFromRuntime(OresFuture.unwrap(failure));
            else receipt.completeFromRuntime(new PoolUpgrade(upgraded, result));
        }

        String actorType() { return type; }

        /**
         * Hand the pool's code to one deploy target, for good. The returned
         * view is the only way to change it from then on.
         *
         * @param outcomes called with the code that ran a request and whether it
         *                 went well: false for a 5xx answer or a crash. Must not block
         */
        PoolCode operate(java.util.function.BiConsumer<SharedCodeImageStore.CodeImage, Boolean> outcomes) {
            supervisor();
            synchronized (this) {
                if (listenerSlots == null) throw new IllegalStateException("only a pooled HTTP handler can be upgraded");
                if (operated || upgrading) throw new IllegalStateException("HTTP worker pool already has an upgrade in progress");
                operated = true;
                this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
            }
            return new PoolCode();
        }

        /**
         * @param workers     live workers of every listener
         * @param wanted      how many of them should run the candidate
         * @param onCandidate how many do
         * @param onStable    how many run the stable code
         * @param next        the next one to switch, or null
         * @param to          the code it should run
         */
        record PoolPlan(int workers, int wanted, int onCandidate, int onStable,
                        Object next, ActorRuntime.ActorCodeExecutor to) { }

        /** Which code the workers of an operated pool run. */
        final class PoolCode {
            private PoolCode() { }

            String actorType() { return type; }
            boolean unary() { return unary; }
            ActorRuntime.ActorCodeExecutor startsOn() { synchronized (Handler.this) { return code; } }

            /** New workers start on this. Those that run already are not changed. */
            void startOn(ActorRuntime.ActorCodeExecutor next) { synchronized (Handler.this) { code = next; } }

            boolean runs(ActorRuntime.ActorCodeExecutor image) {
                for (Worker worker : generations.snapshot()) {
                    if (!worker.actor.done().isDone() && (worker.code == image || worker.switchingTo == image)) return true;
                }
                return false;
            }

            /**
             * Each listener gives the candidate the same share of its workers:
             * none at 0, all at 10,000, and at least one in between.
             *
             * @param candidate null if there is none
             * @param later     workers not to choose now
             */
            PoolPlan plan(ActorRuntime.ActorCodeExecutor candidate, int bps, Set<Object> later) {
                synchronized (Handler.this) {
                    Map<Object, List<Worker>> byListener = new IdentityHashMap<>();
                    for (Worker worker : generations.snapshot()) {
                        if (worker.actor.done().isDone() || worker.admission.sealed()) continue;
                        byListener.computeIfAbsent(worker.owner == null ? this : worker.owner, key -> new ArrayList<>()).add(worker);
                    }
                    int all = 0, wanted = 0, onCandidate = 0, onStable = 0;
                    Worker next = null;
                    ActorRuntime.ActorCodeExecutor to = null;
                    for (List<Worker> workers : byListener.values()) {
                        int share = candidate == null ? 0 : (int) ((workers.size() * (long) bps + 9_999) / 10_000), has = 0;
                        for (Worker worker : workers) {
                            if (worker.code == candidate) has++;
                            else if (worker.code == code) onStable++;
                        }
                        all += workers.size();
                        wanted += share;
                        onCandidate += has;
                        for (Worker worker : workers) {
                            if (next != null) break;
                            boolean candidates = candidate != null && worker.code == candidate;
                            ActorRuntime.ActorCodeExecutor right = candidates ? has > share ? code : candidate
                                    : has < share ? candidate : code;
                            if (worker.code == right || later.contains(worker)) continue;
                            next = worker;
                            to = right;
                        }
                    }
                    return new PoolPlan(all, wanted, onCandidate, onStable, next, to);
                }
            }

            /** Switch the worker of a plan. Requests go to other workers meanwhile. */
            OresFuture<ActorUpgrade.Result> switchOver(PoolPlan plan, ActorUpgrade<Object> how) {
                Worker worker = (Worker) plan.next();
                synchronized (Handler.this) {
                    draining = worker;
                    worker.switchingTo = plan.to();
                }
                OresFuture<ActorUpgrade.Result> receipt = new OresFuture<>();
                OresFuture<ActorUpgrade.Result> switched;
                try {
                    switched = actors().upgrade(worker.actor, how);
                } catch (RuntimeException | Error failure) {
                    switched = OresFuture.failed(failure);
                }
                switched.whenCompleteRuntime((result, failure) -> {
                    synchronized (Handler.this) {
                        draining = null;
                        worker.switchingTo = null;
                        if (result != null && result.outcome() == ActorUpgrade.Outcome.COMMITTED) worker.code = plan.to();
                    }
                    if (failure != null) receipt.failFromRuntime(OresFuture.unwrap(failure));
                    else receipt.completeFromRuntime(result);
                });
                return receipt;
            }

            /** The worker ended, or its listener is stopping it. */
            boolean ended(PoolPlan plan) {
                Worker worker = (Worker) plan.next();
                return worker.admission.sealed() || !actors().isAlive(worker.actor);
            }
        }

        /** One claimed request of a worker, for {@link #operate}'s outcomes. */
        private static final class Turn {
            final SharedCodeImageStore.CodeImage image;
            Boolean good;
            Turn(SharedCodeImageStore.CodeImage image) { this.image = image; }
        }

        private void claimed(State state) {
            if (outcomes == null) return;
            Turn turn = new Turn(actors().currentCodeImage());
            synchronized (state.poolWorker) { state.turn = state.poolWorker.lastTurn = turn; }
        }

        private void answered(State state, int status) {
            Turn turn = state.turn;
            // Without an answer the client left, which says nothing about the code.
            if (turn == null || status == 0) return;
            boolean good = status < 500;
            synchronized (state.poolWorker) {
                if (turn.good != null) return;
                turn.good = good;
            }
            outcomes.accept(turn.image, good);
        }

        private void crashed(Worker worker, Throwable failure) {
            if (outcomes == null || failure == null
                    || OresFuture.unwrap(failure) instanceof ActorRuntime.ActorCancelledException) return;
            SharedCodeImageStore.CodeImage image;
            synchronized (worker) {
                Turn turn = worker.lastTurn;
                // The request that crashed it is the same failure.
                if (turn != null && Boolean.FALSE.equals(turn.good)) return;
                if (turn != null && turn.good == null) turn.good = false;
                image = turn == null ? worker.code.codeImage() : turn.image;
            }
            outcomes.accept(image, false);
        }

        /** Stop an unpublished failed/stale pool; never use for active retirement. */
        void stopUnpublishedPool() {
            supervisor();
            if (listenerSlots == null) return;
            synchronized (this) { poolDiscarded = true; }
            try { stopPool(); }
            finally { pools.remove(this); }
        }

        /**
         * After all accepted exchanges drain, stop workers gracefully without
         * destroying their actor memory or code image. Repeated calls are
         * idempotent and never stop another configuration generation.
         */
        void requestGracefulPoolStop() {
            supervisor();
            final java.util.List<Worker> existing;
            synchronized (this) {
                if (listenerSlots == null) throw new IllegalStateException("handler is not pooled");
                // Graceful stop is idempotent in ActorRuntime. Retry every
                // actor on subsequent calls if one earlier stop signal failed.
                poolDrainRequested = true;
                poolDiscarded = true;
                existing = generations.snapshot();
            }
            Throwable firstFailure = null;
            for (Worker worker : existing) {
                try { worker.admission.seal(); worker.actor.gracefulStop(); }
                catch (RuntimeException | Error failure) {
                    firstFailure = CleanupFailurePrecedence.merge(firstFailure, failure);
                }
            }
            if (firstFailure != null) CleanupFailurePrecedence.throwUnchecked(firstFailure);
        }

        private synchronized long nextDispatchSequence() {
            if (dispatchSequence == Long.MAX_VALUE)
                throw new IllegalStateException("HTTP handler dispatch sequence exhausted");
            return ++dispatchSequence;
        }
        /**
         * Select a worker and reserve its admission fence. The caller releases
         * the reservation once the exchange is handed over, so a worker cannot
         * be certified idle between selection and delivery.
         */
        private synchronized Worker worker(Server listener) {
            if (poolDiscarded || NativeHttp.this.closed)
                throw new RejectedExecutionException("HTTP worker pool discarded or transport closed");
            if (listener != null) {
                if (listener.forcedClose.get())
                    throw new RejectedExecutionException("HTTP listener closed");
                for (Worker warmed : listenerSlots.adopt(this, listener)) warmed.attach(listener);
            }
            var selected = listener == null ? listenerSlots.next(this)
                    : listenerSlots.next(listener, candidate -> candidate.actor.done().isDone()
                            || candidate != draining && candidate.requests.isEmpty() && candidate.admission.idle());
            // Mail sent to a worker that is switching waits, so use another one.
            if (listener != null && draining != null && listenerSlots.size() > 1
                    && selected.previous() == draining)
                selected = listenerSlots.next(listener);
            Worker worker = selected.previous();
            if (worker != null && !worker.actor.done().isDone() && worker.admission.tryReserve()) {
                if (actors().isAlive(worker.actor)) {
                    reused++;
                    if (listener != null) listener.pooledReused.incrementAndGet();
                    return worker;
                }
                // A stopping worker takes no more requests. Its slot gets a new one.
                worker.admission.seal();
                worker.admission.release();
            }
            worker = new Worker(actors().spawnHttpCodeActor(kind, code, type), code);
            worker.admission.tryReserve();
            if (!generations.register(worker)) {
                worker.admission.seal();
                worker.admission.release();
                worker.actor.cancel();
                throw new RejectedExecutionException("HTTP worker pool stopping");
            }
            if (listener != null) worker.attach(listener);
            listenerSlots.replace(listener == null ? this : listener, selected, worker);
            created++;
            if (listener != null) listener.pooledCreated.incrementAndGet();
            Worker attached = worker;
            worker.actor.done().whenCompleteRuntime((ignored, failure) -> {
                attached.admission.seal();
                crashed(attached, failure);
                // This callback may hold actor locks. Aborts and retirement run elsewhere.
                hostTurn(() -> {
                    for (State state : List.copyOf(attached.requests)) state.abort(500);
                    retireAfterExit(attached);
                });
            });
            return worker;
        }
        /** Forget a finished worker only after its carrier has returned. */
        private void retireAfterExit(Worker worker) {
            Server owner = worker.owner;
            try {
                if (!worker.exited()) {
                    // When the runtime closes, the registry still holds the worker.
                    pollAgain(() -> retireAfterExit(worker), closing -> { });
                    return;
                }
            } catch (RuntimeException failure) {
                if (owner != null) owner.failDrain(failure);
                return;
            }
            if (owner != null) owner.pooledWorkers.remove(worker);
            worker.requests.clear();
            generations.retire(worker);
        }
        private synchronized void forgetListener(Server listener) {
            if (listenerSlots != null) listenerSlots.forget(listener);
        }
        private void stopPool() {
            List<Worker> snapshot;
            synchronized (this) {
                snapshot = generations.stopAndSnapshot();
                listenerSlots.clear();
            }
            cancelAll(snapshot);
        }
        private static void cancelAll(Collection<Worker> workers) {
            Throwable firstFailure = null;
            for (Worker worker : workers) {
                try { worker.admission.seal(); worker.actor.cancel(); }
                catch (RuntimeException | Error failure) {
                    firstFailure = CleanupFailurePrecedence.merge(firstFailure, failure);
                }
            }
            if (firstFailure != null) CleanupFailurePrecedence.throwUnchecked(firstFailure);
        }
        private final class Worker {
            final ActorRuntime.ActorRef<Object> actor;
            final Set<State> requests = ConcurrentHashMap.newKeySet();
            final HttpPooledWorkerAdmissionFence admission = new HttpPooledWorkerAdmissionFence();
            final AtomicBoolean stopRequested = new AtomicBoolean();
            /** The only listener this worker serves; null while it is warmed but unused. */
            volatile Server owner;
            /** The code this worker runs; guarded by the handler. */
            volatile ActorRuntime.ActorCodeExecutor code;
            volatile ActorRuntime.ActorCodeExecutor switchingTo;
            /** Guarded by this worker. */
            Turn lastTurn;
            Worker(ActorRuntime.ActorRef<Object> actor, ActorRuntime.ActorCodeExecutor code) {
                this.actor = actor;
                this.code = code;
            }
            Handler pool() { return Handler.this; }
            void attach(Server listener) {
                owner = listener;
                listener.pooledWorkers.add(this);
            }
            boolean exited() {
                return admission.quiescent() && physicallyRetired(actor);
            }
        }
        public void dispatch(Exchange exchange) {
            if (poolDiscarded)
                throw new RejectedExecutionException("discarded HTTP worker pool");
            if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP dispatch belongs to supervisor");
            State state = exchange.state;
            boolean denied;
            synchronized (state) {
                exchange.checkOwner();
                if (state.dispatchInProgress) throw new IllegalStateException("HTTP exchange already dispatching");
                denied = state.server.refusesDispatch();
                if (!denied) {
                    // A timeout during actor startup must not release this request's permit.
                    state.dispatchInProgress = true;
                    state.spawnNanos = System.nanoTime();
                }
            }
            if (denied) { state.abort(503, false); return; }
            long perf = CorePerf.start();
            try {
                if (listenerSlots != null) dispatchPooled(exchange);
                else dispatchFresh(exchange);
            } finally {
                synchronized (state) { state.dispatchInProgress = false; }
                try { state.release(); }
                finally { CorePerf.end(CorePerf.HTTP_DISPATCH, perf); }
            }
        }

        private void dispatchPooled(Exchange exchange) {
            State state = exchange.state;
            Worker selected = null;
            try {
                Worker worker = selected = worker(state.server);
                synchronized (state) {
                    state.poolWorker = worker;
                    worker.requests.add(state);
                    // Reused workers have no per-request startup. Do not retain
                    // one actor.done callback per completed request.
                    state.readyNanos = state.spawnNanos;
                }
                sendWithRequestTraceContext(exchange, () -> worker.actor.send(
                        exchange.moveTo(worker.actor, type, binding,
                                authorityClass, scopeGeneration, nextDispatchSequence(),
                                scopeGeneration > 0, false, unary)));
            } catch (RuntimeException failure) {
                state.abort(state.server.refusesDispatch() ? 503 : 500, false);
            } finally {
                if (selected != null) selected.admission.release();
            }
        }

        private void dispatchFresh(Exchange exchange) {
            State state = exchange.state;
            ActorRuntime.ActorRef<Object> actor = null;
            try {
                long spawnPerf = CorePerf.start();
                actor = actors().spawnHttpCodeActor(kind, code, type);
                CorePerf.end(CorePerf.ACTOR_SPAWN, spawnPerf);
                final ActorRuntime.ActorRef<Object> target = actor;
                // The request owns this actor from here on, also when a timeout
                // has already closed the socket and the exchange never moves.
                boolean expired;
                synchronized (state) {
                    state.actor = target;
                    state.ownsActorLifetime = true;
                    state.actorDoneWaiter = target.done().whenCompleteRuntimeCancellable(
                            (ignored, failure) -> hostTurn(() -> state.abort(500, false)));
                    expired = state.terminal;
                }
                target.done().whenCompleteRuntime((ignored, failure) ->
                        hostTurn(() -> state.observeOwnedActorExit(target)));
                if (expired) { target.cancel(); return; }
                target.ready().whenCompleteRuntime((ignored, failure) -> {
                    long spawn;
                    long ready;
                    synchronized (state) {
                        state.readyNanos = System.nanoTime();
                        spawn = state.spawnNanos;
                        ready = state.readyNanos;
                    }
                    CorePerf.elapsed(CorePerf.ACTOR_READY, spawn, ready);
                });
                sendWithRequestTraceContext(exchange, () -> target.send(
                        exchange.moveTo(target, type, binding,
                                authorityClass, scopeGeneration, nextDispatchSequence(),
                                scopeGeneration > 0, true, unary)));
            } catch (RuntimeException failure) {
                if (actor != null) actor.cancel();
                state.abort(state.server.refusesDispatch() ? 503 : 500);
            }
        }
    }

    public Exchange claim(String token) {
        return claimDispatch(token, null);
    }

    /** Host-only observation: requests handed to an actor that has not claimed them yet. */
    int unclaimedTransfers() { return transfers.size(); }

    /** Compiler-only bridge: typed unary mail contains no transferable write ticket. */
    public UnaryExchange claimUnary(String token, String handlerType) {
        Exchange exchange = claimDispatch(token, Objects.requireNonNull(handlerType));
        return exchange == null ? null : new UnaryExchange(exchange);
    }

    private Exchange claimDispatch(String token, String unaryHandler) {
        Exchange exchange = transfers.get(token);
        if (exchange == null) {
            if (unaryHandler != null) return null;
            throw new IllegalStateException("unknown or already claimed HTTP transfer");
        }
        synchronized (exchange.state) {
            if (unaryHandler != null && exchange.state.terminal) return null;
            exchange.checkOwner();
            DispatchReceipt receipt = exchange.state.dispatchReceipt;
            if (receipt == null || receipt.unary() != (unaryHandler != null)
                    || (unaryHandler != null && !receipt.handlerType().equals(unaryHandler))) {
                throw new SecurityException("HTTP transfer does not match handler protocol");
            }
            if (receipt.attested() || receipt.unary()) {
                Optional<ActorRuntime.ActorId> currentId = ActorRuntime.currentActorId();
                OptionalLong currentGeneration = ActorRuntime.currentActorGeneration();
                ActorRuntime.ActorKind currentKind = ActorRuntime.currentActorKind();
                if (currentId.isEmpty()
                        || currentGeneration.isEmpty()
                        || currentKind == null
                        || !receipt.actorId().equals(currentId.get())
                        || receipt.actorGeneration() != currentGeneration.getAsLong()
                        || receipt.actorKind() != currentKind
                        || receipt.exchangeGeneration() != exchange.generation) {
                    throw new SecurityException("HTTP dispatch receipt does not match current actor incarnation");
                }
            }
            if (!transfers.remove(token, exchange)) throw new IllegalStateException("HTTP transfer already claimed");
            exchange.state.ticket = null;
            exchange.state.claimedNanos = System.nanoTime();
            if (exchange.state.poolWorker != null) exchange.state.poolWorker.pool().claimed(exchange.state);
            CorePerf.elapsed(CorePerf.HTTP_CLAIM, exchange.state.spawnNanos, exchange.state.claimedNanos);
            return exchange;
        }
    }

    private static final class ExpiredUnaryRequest extends IllegalStateException {
        private ExpiredUnaryRequest() { super("unary HTTP request has closed"); }
    }

    /** Read-only request authority tied to the exact admitted logical scheduler frame. */
    public static final class HttpRequestView {
        private record Scope(Exchange exchange, ExecutionContext execution) { }
        private volatile Scope scope;

        private Exchange activeExchange() {
            Scope current = scope;
            if (current == null || current.execution() != OresScheduler.currentExecutionContext()) {
                throw new SecurityException("HTTP request capability is outside its unary receive");
            }
            synchronized (current.exchange().state) { current.exchange().checkOwner(); }
            return current.exchange();
        }

        public String method() { return activeExchange().method(); }
        public String target() { return activeExchange().target(); }
        public String requestId() { return activeExchange().requestId(); }
        public String header(String name) { return activeExchange().header(name); }
        public String query(String name) { return activeExchange().query(name); }
        public OresFuture<Object> bodyText() { return activeExchange().bodyText(); }
    }

    /** Only compiler-trusted receive code holds this response-publication capability. */
    public final class UnaryExchange {
        private final Exchange exchange;
        private final HttpRequestView request = new HttpRequestView();
        private volatile boolean transportAborted;

        private UnaryExchange(Exchange exchange) { this.exchange = exchange; }
        public HttpRequestView request() { return request; }
        public boolean dedicatedActor() { return exchange.state.ownsActorLifetime; }

        public void enter() {
            synchronized (exchange.state) {
                exchange.checkOwner();
                if (request.scope != null) throw new SecurityException("duplicate unary entry");
                request.scope = new HttpRequestView.Scope(exchange, Objects.requireNonNull(
                        OresScheduler.currentExecutionContext(), "unary receive scheduler context"));
            }
        }

        public OresFuture<Object> respond(HttpResponseDraft response) {
            request.activeExchange();
            request.scope = null;
            return exchange.respond(response);
        }

        public OresFuture<Void> mailboxCompletion(OresFuture<?> handler) {
            var receipt = new OresFuture<Void>(() -> false, () -> { });
            Runnable cancelHandler = () -> {
                transportAborted = true;
                handler.cancel(false);
            };
            final boolean alreadyAborted;
            synchronized (exchange.state) {
                alreadyAborted = exchange.state.terminal;
                if (!alreadyAborted) exchange.state.cancelUnaryHandler = cancelHandler;
            }
            handler.whenCompleteRuntime((ignored, failure) -> {
                request.scope = null;
                synchronized (exchange.state) {
                    if (exchange.state.cancelUnaryHandler == cancelHandler)
                        exchange.state.cancelUnaryHandler = null;
                }
                Throwable cause = failure == null ? null : OresFuture.unwrap(failure);
                if (cause == null || cause instanceof ExpiredUnaryRequest
                        || (transportAborted && cause instanceof CancellationException)) {
                    receipt.completeFromRuntime(null);
                } else {
                    exchange.state.abort(500, false);
                    receipt.failFromRuntime(cause);
                }
            });
            if (alreadyAborted) cancelHandler.run();
            return receipt;
        }
    }

    private Object owner() {
        if (ActorRuntime.inActorExecution()) {
            if (ActorRuntime.currentActorRuntime() != actors()) throw new SecurityException("foreign actor runtime");
            return ActorRuntime.currentActorId().orElseThrow();
        }
        if (compiledRoot != null && OresScheduler.current() != compiledRoot)
            throw new SecurityException("compiled HTTP exchange belongs to its authenticated root scheduler");
        return hostOwner;
    }

    public final class Server implements AutoCloseable {
        NativeHttp ownerHttp() { return NativeHttp.this; }
        public boolean ownedBy(NativeHttp http) { return http == NativeHttp.this; }
        public boolean ownsHandler(Handler handler) { return handler.ownerHttp() == NativeHttp.this; }
        private static final int MAX_DISPATCH_LANES = 16;
        private static final long MIN_EXIT_WAIT_MILLIS = 1_000, MAX_EXIT_WAIT_MILLIS = 30_000;
        private final HttpServer transport;
        private final CarrierHttpServer carrier;
        private final OresVM vm;
        private final Semaphore admission;
        private final HttpResponseBodyOpenGate bodyOpenGate;
        private final Semaphore externalStreamSlots;
        private final int bodyLimit, deadlineMillis;
        private final ArrayDeque<Exchange> pending = new ArrayDeque<>();
        private final Set<State> active = ConcurrentHashMap.newKeySet();
        private final ArrayDeque<OresFuture<Object>> acceptWaiters = new ArrayDeque<>();
        private NativeHttpRollingDispatcher rollingOwner;
        private boolean dispatchOwned;
        private volatile boolean stopped;
        private boolean transportStopped, carrierBarrierStarted, drainSettled;
        private final AtomicBoolean forcedClose = new AtomicBoolean();
        // A request leaves `active` before its completion callbacks have returned.
        private final AtomicInteger releasesInProgress = new AtomicInteger();
        private final Set<Handler.Worker> pooledWorkers = ConcurrentHashMap.newKeySet();
        private OresFuture<Object> drained;
        private int peakActive;
        private final AtomicLong accepted = new AtomicLong(), rejected = new AtomicLong(), completed = new AtomicLong();
        // Attribute pooled worker selection to the listener that admitted
        // the exchange. Pool warmup has no listener and stays handler-local.
        private final AtomicLong pooledCreated = new AtomicLong(), pooledReused = new AtomicLong();

        private Server(InetSocketAddress address, int capacity, int bodyLimit, int deadlineMillis,
                       boolean proxy) throws IOException {
            this.admission = new Semaphore(capacity);
            this.bodyLimit = bodyLimit; this.deadlineMillis = deadlineMillis;
            // A timed-out host Supplier can ignore interrupts. Retain its
            // opener slot until it *actually returns*, even after HTTP admission
            // is released, so hostile suppliers cannot create unbounded tasks.
            this.bodyOpenGate = new HttpResponseBodyOpenGate(Math.min(32, capacity), io);
            this.externalStreamSlots = new Semaphore(Math.min(32, capacity));
            vm = context == null ? compiledVm : context.vm();
            if (vm != null) {
                carrier = new CarrierHttpServer(vm, address, capacity, bodyLimit, deadlineMillis, this::receive, proxy);
                transport = null;
                return;
            }
            // Trusted standalone host fixtures have no VM.
            carrier = null;
            configureTransportDefaults();
            transport = HttpServer.create(address, capacity);
            // Preserve the original executor when diagnostics are off. In
            // diagnostic mode, measure the JDK-to-virtual-thread handoff.
            if (CorePerf.enabled() || CoreDebug.enabled()) {
                transport.setExecutor(task -> {
                    long queued = CorePerf.start();
                    io.execute(() -> {
                        CorePerf.end(CorePerf.HTTP_EXECUTOR_QUEUE, queued);
                        if (CoreDebug.enabled()) {
                            CoreDebug.event(CoreDebug.HTTP_EXECUTOR_TASK_STARTED, 0L);
                        }
                        task.run();
                    });
                });
            } else {
                transport.setExecutor(io);
            }
            transport.createContext("/", this::receive);
        }
        private void supervisor() {
            if (ActorRuntime.inActorExecution()) throw new SecurityException("HTTP server is supervisor-owned");
        }
        private boolean refusesDispatch() { return !mayBeginDispatch(closed, forcedClose.get()); }
        public int port() { supervisor(); return carrier != null ? carrier.port() : transport.getAddress().getPort(); }
        public long accepted() { supervisor(); return accepted.get(); }
        public long rejected() { supervisor(); return rejected.get(); }
        public long completed() { supervisor(); return completed.get(); }
        public long pooledCreated() { supervisor(); return pooledCreated.get(); }
        public long pooledReused() { supervisor(); return pooledReused.get(); }
        public int active() { supervisor(); return active.size(); }
        public synchronized int peakActive() { supervisor(); return peakActive; }

        /** A rolling dispatcher exclusively owns this listener's accept lane. */
        synchronized void claimRollingDispatcher(NativeHttpRollingDispatcher owner) {
            supervisor();
            Objects.requireNonNull(owner);
            if (stopped || rollingOwner != null || dispatchOwned
                    || !acceptWaiters.isEmpty() || !pending.isEmpty() || !active.isEmpty())
                throw new IllegalStateException("HTTP accept lane already owned or closed");
            rollingOwner = owner;
        }
        synchronized void releaseRollingDispatcher(NativeHttpRollingDispatcher owner) {
            if (rollingOwner == owner) rollingOwner = null;
        }
        synchronized OresFuture<Object> acceptForRolling(NativeHttpRollingDispatcher owner) {
            if (owner == null || rollingOwner != owner)
                throw new SecurityException("unowned HTTP rolling accept");
            return acceptSingle();
        }
        public synchronized OresFuture<Object> accept() {
            supervisor();
            if (rollingOwner != null || dispatchOwned)
                throw new IllegalStateException("HTTP accept lane reserved by dispatcher");
            return acceptSingle();
        }
        private OresFuture<Object> acceptSingle() {
            if (!acceptWaiters.isEmpty())
                throw new IllegalStateException("only one pending HTTP accept is permitted");
            return acceptOwned();
        }
        private OresFuture<Object> acceptOwned() {
            if (stopped) return OresFuture.failed(new ListenerClosed());
            Exchange exchange = pending.poll();
            while (exchange != null && exchange.state.terminal) exchange = pending.poll();
            if (exchange != null) {
                exchange.state.acceptReadyNanos = System.nanoTime();
                CorePerf.elapsed(CorePerf.HTTP_ACCEPT_QUEUE, exchange.state.queuedNanos,
                        exchange.state.acceptReadyNanos);
                return OresFuture.completed(exchange);
            }
            OresFuture<Object> waiter = new OresFuture<>(() -> false, () -> { });
            acceptWaiters.addLast(waiter);
            return waiter;
        }

        /** A trusted supervisor owns all dispatch lanes until listener shutdown. */
        public OresFuture<Object> serve(int lanes, Function<Exchange, OresFuture<Object>> dispatch) {
            supervisor();
            if (compiledRoot != null) {
                if (OresScheduler.current() != compiledRoot)
                    throw new SecurityException("compiled HTTP dispatch requires its authenticated root scheduler");
                return serveOn(compiledRoot, lanes, dispatch);
            }
            if (context == null || context.isolatePolicy().adversarial())
                throw new SecurityException("HTTP dispatch requires a trusted server context");
            return serveOn(context.vm().rootScheduler(), lanes, dispatch);
        }

        OresFuture<Object> serveOn(OresScheduler scheduler, int lanes,
                Function<Exchange, OresFuture<Object>> dispatch) {
            supervisor();
            Objects.requireNonNull(dispatch, "dispatch");
            if (lanes < 1 || lanes > MAX_DISPATCH_LANES)
                throw new IllegalArgumentException("HTTP dispatch lanes must be 1..16");
            TaskScope scope = scheduler.newTaskScope();
            synchronized (this) {
                if (stopped || rollingOwner != null || dispatchOwned || !acceptWaiters.isEmpty())
                    throw new IllegalStateException("HTTP accept lane already owned or closed");
                dispatchOwned = true;
            }
            OresFuture<Object> served = new OresFuture<>(() -> false, () -> { });
            Throwable startFailure = null;
            try {
                for (int lane = 0; lane < lanes; lane++) {
                    TaskHandle<Object> task = scope.startTask(new DispatchLane(dispatch));
                    task.result().whenCompleteRuntime((ignored, failure) -> {
                        if (failure != null) shutdown(0);
                    });
                }
            } catch (RuntimeException | Error failure) {
                startFailure = failure;
                shutdown(0);
            } finally {
                scope.seal();
            }
            Throwable admissionFailure = startFailure;
            scope.getDone().whenCompleteRuntime((ignored, cleanupFailure) -> {
                if (cleanupFailure != null) served.failFromRuntime(cleanupFailure);
                else if (admissionFailure != null) served.failFromRuntime(admissionFailure);
                else if (scope.firstNonSuccessOutcome() instanceof TaskHandle.Failed<?> failed)
                    served.failFromRuntime(failed.failure());
                else if (scope.firstNonSuccessOutcome() instanceof TaskHandle.Cancelled<?> cancelled)
                    served.failFromRuntime(new CancellationException(cancelled.reason()));
                else served.completeFromRuntime(null);
            });
            return served;
        }

        private final class DispatchLane implements OresScheduler.Task<Object> {
            private final Function<Exchange, OresFuture<Object>> dispatch;
            private Exchange request;

            private DispatchLane(Function<Exchange, OresFuture<Object>> dispatch) {
                this.dispatch = dispatch;
            }

            @Override
            public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) {
                if (resume.failure() != null) {
                    if (request != null) request.state.abort(500);
                    else if (resume.failure() instanceof ListenerClosed) return OresScheduler.done(null);
                    throw new CompletionException(resume.failure());
                }
                if (!resume.initial() && request == null) {
                    Exchange accepted = (Exchange) resume.value();
                    if (!accepted.state.terminal) {
                        request = accepted;
                        try {
                            return OresScheduler.await(dispatch.apply(accepted));
                        } catch (RuntimeException | Error failure) {
                            accepted.state.abort(500);
                            throw failure;
                        }
                    }
                }
                request = null;
                synchronized (Server.this) { return OresScheduler.await(acceptOwned()); }
            }
        }

        private void receive(HttpExchange raw) {
            long perf = CorePerf.start();
            try {
            if (!admission.tryAcquire()) { rejected.incrementAndGet(); reject(raw, 503); return; }
            State state = null;
            // Once registered, the request owns the permit until State.release.
            boolean registered = false;
            try {
                validateRequest(raw);
                state = new State(this, raw);
                OresFuture<Object> next = null;
                Exchange exchange = null;
                boolean denied;
                synchronized (this) {
                    denied = stopped;
                    if (!denied) {
                        active.add(state); registered = true; accepted.incrementAndGet();
                        peakActive = Math.max(peakActive, active.size());
                        state.armDeadline(deadlineMillis);
                        exchange = new Exchange(state, hostOwner, 0);
                        state.queuedNanos = System.nanoTime();
                        next = acceptWaiters.pollFirst();
                        if (next == null) pending.add(exchange);
                        else {
                            state.acceptReadyNanos = state.queuedNanos;
                            CorePerf.elapsed(CorePerf.HTTP_ACCEPT_QUEUE, state.queuedNanos, state.acceptReadyNanos);
                        }
                    }
                }
                if (denied) { admission.release(); reject(raw, 503); return; }
                publishOutsideMonitor(this, next, exchange);
            } catch (IllegalArgumentException invalid) {
                int status = invalid instanceof RequestBodyTooLargeException ? 413 : 400;
                if (registered) state.abort(status);
                else { admission.release(); reject(raw, status); }
            } catch (RuntimeException failure) {
                if (registered) state.abort(500);
                else { admission.release(); raw.close(); }
            }
            } finally {
                CorePerf.end(CorePerf.HTTP_RECEIVE, perf);
            }
        }
        private void validateRequest(HttpExchange raw) {
            // The carrier decoder has already applied every check below to the same bytes.
            if (raw instanceof CarrierHttpServer.Exchange) return;
            if (raw.getRequestURI().isAbsolute() || raw.getRequestURI().getRawAuthority() != null || raw.getRequestURI().getRawFragment() != null)
                throw new IllegalArgumentException("only origin-form request targets are supported");
            String target = raw.getRequestURI().toASCIIString();
            if (target.length() > 8192) throw new IllegalArgumentException("request target too long");
            segments(raw.getRequestURI().getRawPath());
            validateHeadersForAdmission(raw.getRequestHeaders(), raw.getProtocol(), bodyLimit);
        }
        public OresFuture<Object> shutdown(int graceMillis) {
            supervisor();
            if (graceMillis < 0) throw new IllegalArgumentException("negative drain deadline");
            OresFuture<Object> result;
            List<OresFuture<Object>> waiters;
            synchronized (this) {
                if (drained != null) return drained;
                if (stopped) return OresFuture.failed(new ListenerClosed());
                result = drained = new OresFuture<>(() -> false, () -> { });
                waiters = stopAcceptingLocked();
            }
            failAccepts(waiters);
            // A worker that never returns must fail the drain, not hang it. The
            // requests keep their whole grace period first.
            long limitMillis = graceMillis + MIN_EXIT_WAIT_MILLIS
                    + Math.clamp(deadlineMillis, MIN_EXIT_WAIT_MILLIS, MAX_EXIT_WAIT_MILLIS);
            OresFuture<Void> limit = afterMillis(limitMillis);
            limit.whenCompleteRuntime((ignored, failure) -> {
                if (!limit.isCancelled()) failDrain(failure != null ? OresFuture.unwrap(failure)
                        : new TimeoutException("HTTP shutdown timed out waiting for requests and their actors"));
            });
            result.whenCompleteRuntime((ignored, failure) -> limit.cancel(false));
            if (carrier != null) {
                stopCarrier(graceMillis);
                return result;
            }
            // Drain must still be driven if the I/O pool was concurrently shut
            // down. A rejected task must not strand the drained Future.
            HttpResponseCleanupDispatcher.dispatch(io, () -> {
                try { transport.stop((int) (((long) graceMillis + 999) / 1000)); }
                catch (RuntimeException failure) { failDrain(failure); }
                finally { finishTransportStop(); }
            });
            return result;
        }

        private void stopCarrier(int graceMillis) {
            carrier.stop(graceMillis).whenCompleteRuntime((ignored, failure) -> {
                if (failure != null) failDrain(OresFuture.unwrap(failure));
                finishTransportStop();
            });
        }

        /** Abort what is left, then allow the drain to settle. */
        private void finishTransportStop() {
            Throwable firstFailure = null;
            for (State state : List.copyOf(active)) {
                try { state.abort(503); }
                catch (RuntimeException | Error failure) {
                    firstFailure = CleanupFailurePrecedence.merge(firstFailure, failure);
                }
            }
            if (firstFailure != null) failDrain(firstFailure);
            synchronized (this) { transportStopped = true; }
            servers.remove(this);
            completeDrain();
        }

        private void completeDrain() {
            List<Handler.Worker> workers;
            synchronized (this) {
                if (drained == null || drainSettled || carrierBarrierStarted
                        || !readyForCarrierBarrier(transportStopped, active.isEmpty(), releasesInProgress.get()))
                    return;
                carrierBarrierStarted = true;
                workers = List.copyOf(pooledWorkers);
            }
            for (Handler.Worker worker : workers) worker.admission.seal();
            awaitWorkerExit(workers);
        }

        /** Stop this listener's workers after their accepted mail, and wait for their carriers. */
        private void awaitWorkerExit(List<Handler.Worker> workers) {
            synchronized (this) { if (drainSettled) return; }
            try {
                boolean exited = true;
                for (Handler.Worker worker : workers) {
                    if (worker.admission.quiescent() && worker.stopRequested.compareAndSet(false, true))
                        worker.actor.gracefulStop();
                    exited &= worker.exited();
                }
                if (exited) settleDrain(null);
                else pollAgain(() -> awaitWorkerExit(workers), this::failDrain);
            } catch (RuntimeException | Error failure) {
                failDrain(failure);
            }
        }

        private void failDrain(Throwable failure) { settleDrain(Objects.requireNonNull(failure)); }

        private void settleDrain(Throwable failure) {
            synchronized (this) {
                if (drained == null || drainSettled) return;
                drainSettled = true;
            }
            for (Handler pool : List.copyOf(pools)) pool.forgetListener(this);
            if (failure == null) publishOutsideMonitor(this, drained, null);
            else failOutsideMonitor(this, drained, failure);
        }

        /** Caller holds the listener monitor and fails the returned waiters after leaving it. */
        private List<OresFuture<Object>> stopAcceptingLocked() {
            stopped = true;
            List<OresFuture<Object>> waiters = List.copyOf(acceptWaiters);
            acceptWaiters.clear();
            pending.clear();
            return waiters;
        }
        private void failAccepts(List<OresFuture<Object>> waiters) {
            for (OresFuture<Object> waiter : waiters) failOutsideMonitor(this, waiter, new ListenerClosed());
        }

        /** Forced close: abort every request and cancel this listener's workers. */
        @Override public void close() {
            if (!claimForcedClose(forcedClose)) return;
            List<OresFuture<Object>> waiters;
            synchronized (this) { waiters = stopAcceptingLocked(); }
            failDrain(new IllegalStateException("HTTP listener closed before its drain finished"));
            failAccepts(waiters);
            try { if (carrier != null) stopCarrier(0); else transport.stop(0); }
            finally {
                // The carrier server reports its own stop once its turns have returned.
                try { if (carrier == null) finishTransportStop(); }
                finally {
                    for (Handler pool : List.copyOf(pools)) pool.forgetListener(this);
                    Handler.cancelAll(List.copyOf(pooledWorkers));
                }
            }
        }
    }

    private static final class ListenerClosed extends IllegalStateException {
        private ListenerClosed() { super("HTTP server closed"); }
    }

    /**
     * Runtime-minted, actor-bound dispatch provenance. The receipt is kept
     * inside the affine Exchange capability; guest mail contains only the
     * opaque transfer token and cannot forge or mutate these fields.
     */
    private record DispatchReceipt(
            String handlerType,
            String binding,
            String authorityClass,
            long scopeGeneration,
            ActorRuntime.ActorId actorId,
            long actorGeneration,
            ActorRuntime.ActorKind actorKind,
            long exchangeGeneration,
            long sequence,
            State request,
            boolean attested, boolean unary) { }

    private static final Set<String> TRANSPORT_HEADERS = Set.of("content-length", "transfer-encoding",
            "connection", "trailer", "upgrade", "te", "host", "keep-alive", "proxy-connection",
            "http2-settings", "proxy-authenticate", "proxy-authorization");

    private static boolean headerText(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c == 127 || c > 255) return false;
        }
        return true;
    }

    private static String receiptLabel(String value, String label) {
        boolean valid = value != null && !value.isEmpty() && value.length() <= 128;
        for (int i = 0; valid && i < value.length(); i++) {
            char c = value.charAt(i);
            valid = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || i > 0 && (c == '.' || c == '_' || c == ':' || c == '/' || c == '-');
        }
        if (!valid) throw new IllegalArgumentException("invalid HTTP dispatch receipt " + label);
        return value;
    }

    /** A potentially blocking trusted host stream owns a physical permit
     * until both its reader and any separately started close have returned. */
    private static final class ExternalStreamLease {
        private final Semaphore slots;
        private boolean producerDone, cleanupPending, cleanupStarted;
        ExternalStreamLease(Semaphore slots) { this.slots = slots; }
        synchronized boolean pinCleanup() {
            if (producerDone || cleanupStarted) return false;
            cleanupStarted = true;
            cleanupPending = true;
            return true;
        }
        synchronized void producerRetired() {
            if (producerDone) return;
            producerDone = true;
            if (!cleanupPending) slots.release();
        }
        synchronized void cleanupRetired() {
            cleanupPending = false;
            if (producerDone) slots.release();
        }
    }

    private final class State {
        final Server server;
        final HttpExchange raw;
        final List<String> path;
        // Immutable, HTTP-authorized request trace context. Never guest payload.
        final TraceParent traceParent;
        final SemanticTraceBuffer.Scope serverSpan;
        long generation;
        long spawnNanos, readyNanos, movedNanos, claimedNanos;
        Object owner;
        // Response ownership and terminal cancellation share the State lock
        // with the first, irreversible HTTP header attempt.
        final HttpResponseWirePhase wirePhase = new HttpResponseWirePhase();
        boolean busy, committed, bodyRead, streamingBody, suppressBody;
        int bodyBytes;
        volatile boolean terminal;
        volatile InputStream activeResponseInput;
        volatile ExternalStreamLease externalStreamLease;
        boolean transportClosed;
        String ticket;
        DispatchReceipt dispatchReceipt;
        /** Made on first use: most requests are never asked for it. Guarded by this state. */
        private String requestId;
        synchronized String requestId() {
            if (requestId == null) requestId = RequestTokens.next();
            return requestId;
        }
        final long admittedNanos = System.nanoTime();
        volatile long queuedNanos, acceptReadyNanos;
        final OresFuture<Object> completion = new OresFuture<>(() -> false, () -> { });
        int responseStatus;
        String operationId = "";
        int pipelineId = -1, contractId = -1;
        final Map<String, List<String>> params = new LinkedHashMap<>();
        OresFuture<Void> deadline;
        ActorRuntime.ActorRef<?> actor;
        Handler.Worker poolWorker;
        volatile Handler.Turn turn;
        // Only a fresh handler spawned for this exchange is request-owned.
        // Manual and pooled destinations may handle unrelated requests.
        boolean ownsActorLifetime;
        // Set once that actor is done and its carrier has returned.
        boolean ownedActorExited;
        // The permit outlives a timeout that races the hand-off to an actor.
        boolean dispatchInProgress;
        boolean unaryDispatch;
        Runnable cancelUnaryHandler;
        OresFuture.RuntimeWaiterRegistration<?> actorDoneWaiter;
        State(Server server, HttpExchange raw) {
            this.server = server; this.raw = raw; this.path = segments(raw.getRequestURI().getRawPath()); this.owner = hostOwner;
            // Admission already validated raw header count/size. Unknown,
            // malformed or duplicate traceparent is never trusted. The
            // loopback test fixture has no OresContext and never traces.
            List<String> incoming = raw.getRequestHeaders().get("traceparent");
            this.traceParent = admittedServerTraceContext(
                    incoming, context != null && context.autoTrace().enabled());
            String parentId = "";
            if (incoming != null && incoming.size() == 1) {
                parentId = TraceParent.parse(incoming.getFirst())
                        .map(TraceParent::spanId).orElse("");
            }
            this.serverSpan = context == null ? null : context.semanticTrace().begin(
                    this.traceParent, parentId, SemanticTraceBuffer.HTTP_SERVER,
                    SemanticTraceBuffer.Kind.SERVER);
        }
        // Linearize cancellation against success header emission. Never
        // hold this monitor while performing blocking socket I/O.
        boolean beginHeaders() {
            synchronized (this) {
                if (!bodyRead || streamingBody) announceClose(raw);
                return wirePhase.begin(committed, terminal);
            }
        }
        void noteHeadersSent() {
            synchronized (this) { wirePhase.markSent(); }
        }
        synchronized void armDeadline(int millis) {
            long perf = CorePerf.start();
            long delay = TimeUnit.MILLISECONDS.toNanos(millis);
            OresVM vm = vm();
            OresFuture<Void> timer = vm == null ? localTimers.afterNanos(delay)
                    : vm.nioReadiness().afterNanos(delay);
            deadline = timer;
            timer.whenCompleteRuntime((ignored, failure) -> {
                if (timer.isCancelled()) return;
                if (raw instanceof CarrierHttpServer.Exchange exchange) {
                    exchange.submit(() -> abort(failure == null ? 504 : 503, true, timer),
                            () -> abort(503, true, timer));
                    return;
                }
                // A carrier timer only publishes host transport work. Legacy
                // HttpExchange cleanup can block until the transport is replaced.
                HttpResponseCleanupDispatcher.dispatch(io, () ->
                        abort(failure == null ? 504 : 503, true, timer));
            });
            CorePerf.end(CorePerf.HTTP_TIMER_SCHEDULE, perf);
        }
        private void cancelDeadlineLocked() {
            OresFuture<Void> timer = deadline;
            deadline = null;
            if (timer != null) timer.cancelFromRuntime();
        }
        // Keep admission until final bytes have physically drained.
        volatile boolean awaitingFinalFlush;
        boolean finalFlushAborted;
        void carrierRetired() {
            synchronized (this) { transportClosed = true; awaitingFinalFlush = false; }
            release();
        }

        void abort(int status) { abort(status, true); }
        void abort(int status, boolean cancelOwner) { abort(status, cancelOwner, null); }
        private void abort(int status, boolean cancelOwner, OresFuture<Void> expectedDeadline) {
            boolean send, alreadyClosed, cancelFlush;
            Runnable cancelHandler;
            synchronized (this) {
                if (expectedDeadline != null && deadline != expectedDeadline) return;
                if (cancelOwner) cancelDeadlineLocked();
                alreadyClosed = terminal;
                cancelFlush = alreadyClosed && cancelOwner && awaitingFinalFlush;
                if (cancelFlush) {
                    finalFlushAborted = true;
                    responseStatus = 0;
                }
                // A reserved response that never reached the wire may still
                // fail precommit. Once an emission attempt starts, never
                // synthesize a second HTTP status.
                send = raw instanceof CarrierHttpServer.Exchange exchange
                        ? !terminal && !busy && !exchange.wireSubmitted()
                        : wirePhase.maySendError(terminal, busy);
                if (!terminal) responseStatus = send ? status : 0;
                terminal = true;
                cancelHandler = alreadyClosed ? null : cancelUnaryHandler;
                cancelUnaryHandler = null;
            }
            // Never perform socket I/O or actor cancellation while holding the ownership monitor.
            if (actor != null && ownsActorLifetime && cancelOwner) actor.cancel();
            if (alreadyClosed) {
                if (cancelFlush && raw instanceof CarrierHttpServer.Exchange exchange) {
                    exchange.closeAsync().whenCompleteRuntime((ignored, failure) -> carrierRetired());
                } else release();
                return;
            }
            InputStream responseInput = activeResponseInput;
            // A hostile InputStream.close() can block. Never wait for producer
            // cleanup before closing the network exchange or releasing admission.
            ExternalStreamLease streamLease = externalStreamLease;
            if (responseInput != null && (streamLease == null || streamLease.pinCleanup())) {
                HttpResponseCleanupDispatcher.dispatch(io, () -> {
                    try { responseInput.close(); }
                    catch (IOException ignored) { }
                    finally { if (streamLease != null) streamLease.cleanupRetired(); }
                });
            }
            if (raw instanceof CarrierHttpServer.Exchange exchange) {
                if (send) {
                    rejectOnCarrier(exchange, status).whenCompleteRuntime((ignored, failed) -> {
                        if (failed != null) synchronized (this) { responseStatus = 0; }
                        carrierRetired();
                    });
                } else {
                    exchange.closeAsync().whenCompleteRuntime((ignored, failure) -> carrierRetired());
                }
            } else HttpResponseCleanupDispatcher.dispatch(io, () -> {
                try {
                    if (send) reject(raw, status); else raw.close();
                } finally {
                    synchronized (this) { transportClosed = true; }
                    release();
                }
            });
            if (cancelHandler != null) cancelHandler.run();
        }
        void finish() throws IOException {
            synchronized (this) {
                // An abort/deadline may win after the wire writer finishes.
                // Do not resolve the actor's respond()/finish() Future as
                // successful when the request has already been terminated.
                HttpResponseWirePhase.requireLiveFinish(terminal);
                terminal = true;
                if (raw instanceof CarrierHttpServer.Exchange) {
                    awaitingFinalFlush = true;
                    return;
                }
                // Fresh request actors still owe their physical retirement.
                // Release revokes the deadline only after that debt is gone.
            }
            try { raw.close(); } finally { synchronized (this) { transportClosed = true; } release(); }
        }
        void observeOwnedActorExit(ActorRuntime.ActorRef<?> owned) {
            try {
                if (!physicallyRetired(owned)) {
                    pollAgain(() -> observeOwnedActorExit(owned), server::failDrain);
                    return;
                }
            } catch (RuntimeException failure) {
                // An unknown exit is never reported as a clean one.
                server.failDrain(failure);
                return;
            }
            synchronized (this) { ownedActorExited = true; }
            release();
        }
        void release() {
            // Fresh handlers hold admission through actor finalization. Explicit
            // pools bound worker count separately and release closed exchanges;
            // subsequent mail still waits for the current receive to finish.
            synchronized (this) {
                if (!canRetireRequest(transportClosed, dispatchInProgress,
                        !ownsActorLifetime || ownedActorExited)) return;
                if (actorDoneWaiter != null) {
                    actorDoneWaiter.detach();
                    actorDoneWaiter = null;
                }
                if (ticket != null) { transfers.remove(ticket); ticket = null; }
                dispatchReceipt = null;
                cancelDeadlineLocked();
            }
            // Counted before leaving `active`, so a drain cannot finish in between.
            server.releasesInProgress.incrementAndGet();
            try { retire(); }
            catch (RuntimeException | Error failure) { server.failDrain(failure); throw failure; }
            finally {
                server.releasesInProgress.decrementAndGet();
                server.completeDrain();
            }
        }
        private void retire() {
            boolean retired;
            synchronized (server) {
                retired = server.active.remove(this);
                if (retired) {
                    server.pending.removeIf(exchange -> exchange.state == this);
                }
            }
            if (retired) {
                // Logical SERVER completion is the physical HTTP exchange
                // retirement, not the initial request dispatch or Future
                // allocation. Terminal racing paths funnel through this
                // single admission-removal winner.
                int completedStatus;
                synchronized (this) { completedStatus = responseStatus; }
                SemanticTraceBuffer.finish(serverSpan, completedStatus,
                        completedStatus == 0 || completedStatus >= 500);
                if (poolWorker != null) {
                    poolWorker.requests.remove(this);
                    poolWorker.pool().answered(this, completedStatus);
                }
                if (CorePerf.enabled()) {
                    CorePerf.elapsed(CorePerf.HTTP_LIFETIME, admittedNanos, System.nanoTime());
                }
                server.admission.release();
                server.completed.incrementAndGet();
                completion.completeFromRuntime((long) completedStatus);
            }
        }
    }

    /** A generation-bound capability; moving invalidates every alias of the sender wrapper. */
    public final class Exchange {
        private final State state;
        private final Object owner;
        private final long generation;
        private Exchange(State state, Object owner, long generation) {
            this.state = state; this.owner = owner; this.generation = generation;
        }
        private void checkOwner() {
            if (state.terminal) {
                if (state.unaryDispatch) throw new ExpiredUnaryRequest();
                throw new IllegalStateException("HTTP exchange is closed");
            }
            if (generation != state.generation || !owner.equals(state.owner)) throw new IllegalStateException("HTTP exchange has moved");
            if (!owner.equals(NativeHttp.this.owner())) throw new SecurityException("HTTP exchange belongs to another execution domain");
        }
        public String moveTo(ActorRuntime.ActorRef<?> destination) {
            return moveTo(destination, "manual", "manual", "unscoped", 0, 0, false, false, false);
        }

        String moveTo(ActorRuntime.ActorRef<?> destination, String handlerType,
                              String binding, String authorityClass, long scopeGeneration,
                              long sequence, boolean attested, boolean ownsActorLifetime, boolean unary) {
            synchronized (state) {
                checkOwner();
                if (ActorRuntime.inActorExecution()) throw new SecurityException("only the supervisor may dispatch an HTTP exchange");
                if (state.busy || state.committed) throw new IllegalStateException("cannot move an active HTTP exchange");
                if (!actors().isAlive(destination)) throw new IllegalStateException("destination actor is not alive");
                if (destination.kind() == ActorRuntime.ActorKind.UNTRUSTED) throw new SecurityException("HTTP exchange transfer to untrusted actors is not supported");
                if (attested && (scopeGeneration <= 0 || sequence <= 0))
                    throw new IllegalArgumentException("attested HTTP dispatch generation and sequence must be positive");
                state.movedNanos = System.nanoTime();
                state.generation++;
                state.owner = destination.id();
                state.actor = destination;
                state.ownsActorLifetime = ownsActorLifetime;
                state.unaryDispatch = unary;
                state.dispatchReceipt = new DispatchReceipt(
                        receiptLabel(handlerType, "handler"),
                        receiptLabel(binding, "binding"),
                        receiptLabel(authorityClass, "authority class"),
                        scopeGeneration,
                        destination.id(),
                        destination.generation(),
                        destination.kind(),
                        state.generation,
                        sequence,
                        state,
                        attested, unary);
                String token = RequestTokens.next(); state.ticket = token;
                Exchange moved = new Exchange(state, destination.id(), state.generation);
                transfers.put(token, moved);
                if (state.poolWorker == null && state.actorDoneWaiter == null) {
                    state.actorDoneWaiter = destination.done().whenCompleteRuntimeCancellable(
                            (ignored, failure) -> hostTurn(() -> state.abort(500, false)));
                }
                return token;
            }
        }
        private void supervisorMetadata() {
            checkOwner();
            if (ActorRuntime.inActorExecution() || state.committed || state.busy)
                throw new SecurityException("route metadata is set by supervisor before dispatch");
        }
        public void route(String operation, int pipeline, int contract) {
            synchronized (state) { supervisorMetadata(); state.operationId = operation; state.pipelineId = pipeline; state.contractId = contract; }
        }
        public void addParam(String name, String value) {
            synchronized (state) { supervisorMetadata(); state.params.computeIfAbsent(name, key -> new ArrayList<>()).add(value); }
        }
        public String param(String name) { synchronized (state) { checkOwner(); return state.params.getOrDefault(name, List.of("")).getFirst(); } }
        public int paramSize(String name) { synchronized (state) { checkOwner(); return state.params.getOrDefault(name, List.of()).size(); } }
        public String paramAt(String name, int index) { synchronized (state) { checkOwner(); return state.params.getOrDefault(name, List.of()).get(index); } }
        public boolean canRespond() {
            synchronized (state) {
                return owner.equals(NativeHttp.this.owner()) && generation == state.generation
                    && !state.terminal && !state.busy && !state.committed;
            }
        }
        public String serverTiming() { return "actor-startup;dur=" + startupNanos() / 1_000_000.0 + ", move-to-claim;dur=" + transferNanos() / 1_000_000.0; }
        public long startupNanos() { synchronized (state) { checkOwner(); return state.spawnNanos == 0 ? 0 : Math.max(0, state.readyNanos - state.spawnNanos); } }
        public long transferNanos() { synchronized (state) { checkOwner(); return state.claimedNanos == 0 ? 0 : Math.max(0, state.claimedNanos - state.movedNanos); } }
        public long admittedNanos() { synchronized (state) { checkOwner(); return state.admittedNanos; } }
        public long queuedNanos() { synchronized (state) { checkOwner(); return state.queuedNanos; } }
        public long acceptReadyNanos() { synchronized (state) { checkOwner(); return state.acceptReadyNanos; } }
        public OresFuture<Object> completion() { synchronized (state) { checkOwner(); return state.completion; } }
        public String requestId() { synchronized (state) { checkOwner(); return state.requestId(); } }

        private DispatchReceipt claimedDispatchReceipt() {
            checkOwner();
            DispatchReceipt receipt = state.dispatchReceipt;
            if (receipt == null || !receipt.attested() || state.ticket != null
                    || receipt.exchangeGeneration() != generation
                    || receipt.request() != state) {
                throw new SecurityException("no claimed attested HTTP dispatch receipt");
            }
            return receipt;
        }

        public boolean dispatchReceiptValid(String expectedHandler, String expectedBinding,
                                            String expectedAuthorityClass,
                                            long expectedScopeGeneration) {
            synchronized (state) {
                DispatchReceipt receipt = claimedDispatchReceipt();
                Optional<ActorRuntime.ActorId> currentId = ActorRuntime.currentActorId();
                OptionalLong currentGeneration = ActorRuntime.currentActorGeneration();
                ActorRuntime.ActorKind currentKind = ActorRuntime.currentActorKind();
                return currentId.isPresent()
                        && currentGeneration.isPresent()
                        && currentKind != null
                        && receipt.actorId().equals(currentId.get())
                        && receipt.actorGeneration() == currentGeneration.getAsLong()
                        && receipt.actorKind() == currentKind
                        && receipt.handlerType().equals(expectedHandler)
                        && receipt.binding().equals(expectedBinding)
                        && receipt.authorityClass().equals(expectedAuthorityClass)
                        && receipt.scopeGeneration() == expectedScopeGeneration;
            }
        }

        public String dispatchHandler() {
            synchronized (state) { return claimedDispatchReceipt().handlerType(); }
        }
        public String dispatchBinding() {
            synchronized (state) { return claimedDispatchReceipt().binding(); }
        }
        public String dispatchAuthorityClass() {
            synchronized (state) { return claimedDispatchReceipt().authorityClass(); }
        }
        public long dispatchScopeGeneration() {
            synchronized (state) { return claimedDispatchReceipt().scopeGeneration(); }
        }
        public long dispatchActorGeneration() {
            synchronized (state) { return claimedDispatchReceipt().actorGeneration(); }
        }
        public long dispatchExchangeGeneration() {
            synchronized (state) { return claimedDispatchReceipt().exchangeGeneration(); }
        }
        public long dispatchSequence() {
            synchronized (state) { return claimedDispatchReceipt().sequence(); }
        }
        public String operationId() { synchronized (state) { checkOwner(); return state.operationId; } }
        public int pipelineId() { synchronized (state) { checkOwner(); return state.pipelineId; } }
        public int contractId() { synchronized (state) { checkOwner(); return state.contractId; } }
        public String cookie(String name) {
            for (String item : header("Cookie").split(";")) {
                String[] pair = item.trim().split("=", 2);
                if (pair.length == 2 && pair[0].equals(name)) return pair[1];
            }
            return "";
        }
        public String method() { synchronized (state) { checkOwner(); return state.raw.getRequestMethod(); } }
        public String target() { synchronized (state) { checkOwner(); return state.raw instanceof CarrierHttpServer.Exchange carried
                ? carried.target() : state.raw.getRequestURI().toASCIIString(); } }
        public int pathSize() { synchronized (state) { checkOwner(); return state.path.size(); } }
        public String pathAt(int index) { synchronized (state) { checkOwner(); return state.path.get(index); } }
        public String header(String name) { synchronized (state) { checkOwner(); return Objects.toString(state.raw.getRequestHeaders().getFirst(name), ""); } }
        public String query(String name) {
            synchronized (state) {
                checkOwner();
                String query = state.raw.getRequestURI().getRawQuery();
                if (query == null) return "";
                for (String pair : query.split("&")) {
                    String[] parts = pair.split("=", 2);
                    if (decode(parts[0], true).equals(name)) return parts.length == 1 ? "" : decode(parts[1], true);
                }
                return "";
            }
        }
        public void setHeader(String name, String value) {
            synchronized (state) {
                checkOwner();
                if (state.committed || state.busy) throw new IllegalStateException("response already started");
                if (name == null || value == null)
                    throw responseHeaderError("invalid HTTP header");
                long bytes = (long) name.length() + value.length() + 4;
                if (bytes > 32768) throw responseHeaderError("response headers exceed configured bounds");
                if (!Http1Input.token(name) || !headerText(value))
                    throw responseHeaderError("invalid HTTP header");
                if (TRANSPORT_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
                    throw responseHeaderError("transport-owned response header");
                int fields = 1;
                for (Map.Entry<String, List<String>> existing : state.raw.getResponseHeaders().entrySet()) {
                    if (existing.getKey().equalsIgnoreCase(name)) continue;
                    for (String item : existing.getValue()) {
                        fields++;
                        bytes += (long) existing.getKey().length() + item.length() + 4;
                    }
                }
                if (fields > 100 || bytes > 32768)
                    throw responseHeaderError("response headers exceed configured bounds");
                state.raw.getResponseHeaders().set(name, value);
            }
        }
        private RuntimeException responseHeaderError(String message) {
            // A checked caller-input rejection is an ordinary source Error.
            // Both the interpreted and compiled guest boundaries see the same
            // bounded payload. The trusted Java embedding API remains unchanged.
            if (context != null || compiledRoot != null)
                return GuestOrdinaryThrow.signal(GuestErrorValue.baseError(message));
            return new IllegalArgumentException(message);
        }
        public OresFuture<Object> bodyText() {
            synchronized (state) {
                checkOwner();
                if (state.busy) throw new IllegalStateException("await the pending HTTP operation first");
                if (state.bodyRead) throw new IllegalStateException("request body already consumed");
                state.bodyRead = true;
            }
            return bodyOperation(() -> {
                byte[] bytes = state.raw.getRequestBody().readNBytes(state.server.bodyLimit + 1);
                if (bytes.length > state.server.bodyLimit) throw new RequestBodyTooLargeException();
                return utf8(bytes);
            });
        }
        public OresFuture<Object> readChunk(int maximum) {
            if (maximum < 1 || maximum > 65536) throw new IllegalArgumentException("chunk size must be 1..65536");
            synchronized (state) {
                checkOwner();
                if (state.busy) throw new IllegalStateException("await the pending HTTP operation first");
                if (state.bodyRead && !state.streamingBody) throw new IllegalStateException("request body already consumed");
                state.streamingBody = true; state.bodyRead = true;
            }
            return bodyOperation(() -> {
                byte[] bytes = state.raw.getRequestBody().readNBytes(Math.min(maximum, state.server.bodyLimit - state.bodyBytes + 1));
                state.bodyBytes += bytes.length;
                if (state.bodyBytes > state.server.bodyLimit) throw new RequestBodyTooLargeException();
                List<Object> owned = new ArrayList<>(bytes.length);
                for (byte value : bytes) owned.add((long) (value & 255));
                return owned;
            });
        }
        /**
         * Trusted host transport adapter for the planned unary HttpResponse result.
         * Caller ownership is still enforced by operation(...). The response is
         * consumed once and the stream runs on a virtual I/O worker. This does
         * not expose HttpResponseDraft to Oreslang guest code.
         */
        public OresFuture<Object> respond(HttpResponseDraft draft) {
            Objects.requireNonNull(draft, "response");
            if (!draft.streaming() && draft.bufferedLength() > state.server.bodyLimit)
                throw new IllegalArgumentException("buffered response exceeds configured limit");
            return operation(() -> {
                synchronized (state) {
                    if (state.terminal) throw new IllegalStateException("HTTP request was cancelled before response commitment");
                    if (state.committed) throw new IllegalStateException("response already started");
                    // Preflight must be non-I/O, non-consuming, and serialized
                    // with setHeader, cancellation and exchange ownership.
                    draft.preflight(state.raw);
                    draft.claim();
                    state.committed = true;
                    state.responseStatus = draft.status();
                }
                if (draft.streaming() && state.raw instanceof CarrierHttpServer.Exchange transport)
                    transport.enableProgressiveHostStream();
                draft.writeClaimedTo(state.raw, () -> state.terminal,
                        input -> state.activeResponseInput = input,
                        () -> draft.streaming()
                                ? state.server.bodyOpenGate.open(draft, () -> state.terminal,
                                TimeUnit.MILLISECONDS.toNanos(state.server.deadlineMillis)
                                        - (System.nanoTime() - state.admittedNanos))
                                : draft.openBody(),
                        state::beginHeaders, state::noteHeadersSent);
                state.finish();
                return null;
            }, false, draft.streaming());
        }

        public OresFuture<Object> respond(int status, String contentType, String body) {
            return respondBuffer(status, contentType, body.getBytes(StandardCharsets.UTF_8));
        }
        public OresFuture<Object> respondBytes(int status, String contentType, List<?> values) {
            return respondBuffer(status, contentType, byteBuffer(values, state.server.bodyLimit));
        }
        private OresFuture<Object> respondBuffer(int status, String contentType, byte[] bytes) {
            validateStatus(status); setHeader("Content-Type", contentType);
            if (bytes.length > state.server.bodyLimit) throw new IllegalArgumentException("response too large");
            return operation(() -> {
                synchronized (state) {
                    if (state.committed) throw new IllegalStateException("response already started");
                    state.committed = true;
                    state.responseStatus = status;
                }
                boolean noBody = noBody(status);
                if (state.raw.getRequestMethod().equals("HEAD") && status != 204 && status != 205)
                    state.raw.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
                if (!state.beginHeaders()) throw new IOException("HTTP request cancelled before response headers");
                state.raw.sendResponseHeaders(status, noBody || bytes.length == 0 ? -1 : bytes.length);
                state.noteHeadersSent();
                if (!noBody && bytes.length != 0) state.raw.getResponseBody().write(bytes);
                state.finish(); return null;
            });
        }
        public OresFuture<Object> start(int status, String contentType) {
            validateStatus(status); setHeader("Content-Type", contentType);
            return operation(() -> {
                synchronized (state) {
                    if (state.committed) throw new IllegalStateException("response already started");
                    state.committed = true;
                    state.responseStatus = status;
                }
                state.suppressBody = noBody(status);
                if (!state.beginHeaders()) throw new IOException("HTTP request cancelled before response headers");
                state.raw.sendResponseHeaders(status, state.suppressBody ? -1 : 0);
                state.noteHeadersSent();
                return null;
            });
        }
        public OresFuture<Object> write(String text) { return writeBuffer(text.getBytes(StandardCharsets.UTF_8)); }
        public OresFuture<Object> writeBytes(List<?> values) { return writeBuffer(byteBuffer(values, Math.min(65536, state.server.bodyLimit))); }
        private OresFuture<Object> writeBuffer(byte[] bytes) {
            if (bytes.length > state.server.bodyLimit) throw new IllegalArgumentException("response chunk too large");
            return operation(() -> {
                if (!state.committed) throw new IllegalStateException("response not started");
                if (!state.suppressBody) { state.raw.getResponseBody().write(bytes); state.raw.getResponseBody().flush(); }
                return null;
            });
        }
        public OresFuture<Object> finish() { return operation(() -> { if (!state.committed) throw new IllegalStateException("response not started"); state.finish(); return null; }); }
        public void abort() { synchronized (state) { checkOwner(); } state.abort(500); }

        /** Stream an origin body to this client with the guest's status and media type. */
        public OresFuture<Object> relay(int status, String contentType, OriginClient.Body body, long maximum) {
            OriginClient.Stream stream = body.take();
            try {
                if (status < 200 || status > 599) throw OriginClient.error("HTTP status must be in 200..599");
                setHeader("Content-Type", contentType);
            } catch (RuntimeException | Error invalid) { stream.close(); throw invalid; }
            return relay(status, null, stream, maximum);
        }

        /** Stream a whole origin response: status, end-to-end headers and body. */
        public OresFuture<Object> relayResponse(OriginClient.Response response, long maximum) {
            OriginClient.Stream stream = response.takeAll();
            return relay(stream.head.status, stream.head, stream, maximum);
        }

        private OresFuture<Object> relay(int status, OriginClient.Head copied, OriginClient.Stream stream, long maximum) {
            OresFuture<Object> result = new OresFuture<>(() -> false, () -> { });
            try {
                if (maximum < 0 || maximum > Integer.MAX_VALUE) throw OriginClient.error("invalid HTTP relay limit");
                CarrierHttpServer.Exchange client = beginDirect();
                origins.relay(client, status, copied, stream, maximum, new DirectSide(client, result, false));
            } catch (RuntimeException | Error refused) { stream.close(); throw refused; }
            return result;
        }

        /** Send this request, with its end-to-end headers and its body, to a pooled origin. */
        public OresFuture<Object> forward(String method, String url, List<?> headers, long maximumBody) {
            byte[] body = null;
            boolean chunked;
            CarrierHttpServer.Exchange client;
            synchronized (state) {
                checkOwner();
                if (state.busy) throw new IllegalStateException("await the pending HTTP operation first");
                if (!(state.raw instanceof CarrierHttpServer.Exchange carried))
                    throw new IllegalStateException("HTTP forwarding requires a VM transport");
                client = carried;
                chunked = client.getRequestHeaders().containsKey("Transfer-Encoding");
                if (chunked || client.getRequestHeaders().containsKey("Content-Length")) {
                    if (state.bodyRead) return OresFuture.failed(OriginClient.error("request body already consumed"));
                    if (client.requestBytes() > maximumBody)
                        return OresFuture.failed(OriginClient.error("HTTP request body exceeds its forward limit"));
                    state.bodyRead = true;
                    try { body = client.getRequestBody().readAllBytes(); }
                    catch (IOException impossible) { throw new IllegalStateException(impossible); }
                }
            }
            return origins.forward(client.requestFields(), body, chunked, method, url, headers, maximumBody);
        }

        /** Connect to {@code authority} and copy bytes both ways until both directions end. */
        public OresFuture<Object> tunnel(String authority, long idleMillis) {
            OresFuture<Object> result = new OresFuture<>(() -> false, () -> { });
            synchronized (state) {
                checkOwner();
                if (!state.raw.getRequestMethod().equals("CONNECT"))
                    return OresFuture.failed(OriginClient.error("a tunnel requires the CONNECT method"));
            }
            CarrierHttpServer.Exchange client = beginDirect();
            DirectSide side = new DirectSide(client, result, true);
            // Leave time to answer 502 before the listener's own deadline closes the client.
            long connect = TimeUnit.MILLISECONDS.toNanos(Math.min(10_000, Math.max(1, state.server.deadlineMillis / 2)));
            try { origins.tunnel(client, authority, idleMillis, connect, side); }
            catch (GuestOrdinaryThrow refused) { side.failed(refused, false); }
            catch (RuntimeException | Error failure) { side.failed(failure, false); throw failure; }
            return result;
        }

        private CarrierHttpServer.Exchange beginDirect() {
            synchronized (state) {
                checkOwner();
                if (state.busy) throw new IllegalStateException("await the pending HTTP operation first");
                if (state.committed) throw new IllegalStateException("response already started");
                if (!(state.raw instanceof CarrierHttpServer.Exchange client))
                    throw new IllegalStateException("proxy operations require a VM transport");
                state.busy = true;
                return client;
            }
        }

        /** Settles the exchange for an operation that writes to the client socket itself. */
        private final class DirectSide implements OriginClient.ClientSide {
            private final CarrierHttpServer.Exchange client;
            private final OresFuture<Object> result;
            private final boolean tunnel;
            DirectSide(CarrierHttpServer.Exchange client, OresFuture<Object> result, boolean tunnel) {
                this.client = client; this.result = result; this.tunnel = tunnel;
            }

            @Override public void committed(int status) throws IOException {
                synchronized (state) {
                    if (state.terminal) throw new IOException("HTTP request was cancelled before response commitment");
                    state.committed = true;
                    state.responseStatus = status;
                    // The tunnel has its own idle limit.
                    if (tunnel) state.cancelDeadlineLocked();
                }
                if (!state.beginHeaders()) throw new IOException("HTTP request cancelled before response headers");
                state.noteHeadersSent();
            }

            @Override public void finished() {
                boolean late;
                synchronized (state) {
                    state.busy = false;
                    late = state.terminal;
                    state.terminal = true;
                }
                if (late) { result.failFromRuntime(OriginClient.error("HTTP request was cancelled")); return; }
                if (tunnel) client.closeAsync().whenCompleteRuntime((ignored, failure) -> state.carrierRetired());
                else { client.retire(true); state.carrierRetired(); }
                result.completeFromRuntime(null);
            }

            @Override public void failed(Throwable cause, boolean wire) {
                synchronized (state) { state.busy = false; }
                if (wire) state.abort(500);
                result.failFromRuntime(cause);
            }
        }

        /**
         * Host CONTROL cancellation of a request whose capability may already
         * have moved into an actor. Not a guest-visible exchange operation.
         * Owner validation uses the listener's exclusive rolling lane instead
         * of mutable exchange ownership, and actual abort is outside its lock.
         */
        void abortFromRollingDispatcher(NativeHttpRollingDispatcher dispatcher) {
            if (ActorRuntime.inActorExecution())
                throw new SecurityException("rolling cancellation belongs to CONTROL");
            synchronized (state.server) {
                if (dispatcher == null || state.server.rollingOwner != dispatcher)
                    throw new SecurityException("foreign HTTP rolling cancellation");
            }
            state.abort(500);
        }
        private boolean noBody(int status) { return state.raw.getRequestMethod().equals("HEAD") || status == 204 || status == 205 || status == 304; }
        private OresFuture<Object> bodyOperation(Callable<Object> operation) {
            return operation(operation, true);
        }
        private OresFuture<Object> operation(Callable<Object> operation) {
            return operation(operation, false);
        }
        private OresFuture<Object> operation(Callable<Object> operation, boolean requestBodyRead) {
            return operation(operation, requestBodyRead, false);
        }

        private OresFuture<Object> operation(Callable<Object> operation, boolean requestBodyRead, boolean externalStream) {
            ExternalStreamLease streamLease = null;
            boolean deniedStream = false;
            synchronized (state) {
                checkOwner();
                if (state.busy) throw new IllegalStateException("await the pending HTTP operation first");
                if (externalStream && state.server.vm != null) {
                    if (state.server.externalStreamSlots.tryAcquire()) {
                        streamLease = new ExternalStreamLease(state.server.externalStreamSlots);
                        state.externalStreamLease = streamLease;
                    } else deniedStream = true;
                }
                state.busy = !deniedStream;
            }
            if (deniedStream) {
                state.abort(503);
                return OresFuture.failed(new RejectedExecutionException("HTTP host stream capacity exhausted"));
            }
            final ExternalStreamLease lease = streamLease;
            OresFuture<Object> result = new OresFuture<>(() -> false, () -> { });
            long queued = CorePerf.start();
            try {
                // Only an external host InputStream supplier may block.
                Runnable denied = () -> {
                    synchronized (state) { state.busy = false; }
                    state.abort(503);
                    result.failFromRuntime(new RejectedExecutionException("HTTP operation transport denied"));
                };
                Executor executor = state.raw instanceof CarrierHttpServer.Exchange transport && !externalStream
                        ? task -> transport.submit(task, denied) : io;
                executor.execute(() -> {
                    CorePerf.end(CorePerf.HTTP_IO_QUEUE, queued);
                    long workPerf = CorePerf.start();
                    try {
                        synchronized (state) {
                            if (state.terminal) throw new IOException("HTTP operation cancelled before execution");
                        }
                        Object value = operation.call();
                        if (state.raw instanceof CarrierHttpServer.Exchange transport) {
                            boolean last = state.awaitingFinalFlush;
                            Runnable flush = () -> transport.flush(last).whenCompleteRuntime((ignored, error) -> {
                                Throwable terminalFailure = error;
                                synchronized (state) {
                                    state.busy = false;
                                    if (!last && state.terminal && terminalFailure == null)
                                        terminalFailure = new IOException("HTTP operation cancelled before settlement");
                                    if (last) {
                                        if (state.finalFlushAborted && terminalFailure == null)
                                            terminalFailure = new IOException("HTTP final response cancelled before flush");
                                        if (terminalFailure != null) state.responseStatus = 0;
                                        else state.awaitingFinalFlush = false;
                                    }
                                }
                                if (last && terminalFailure != null) {
                                    Throwable failed = terminalFailure;
                                    transport.closeAsync().whenCompleteRuntime((closed, closeError) -> {
                                        state.carrierRetired();
                                        result.failFromRuntime(failed);
                                    });
                                } else if (last) {
                                    transport.retire(true);
                                    state.carrierRetired();
                                    result.completeFromRuntime(value);
                                } else if (terminalFailure != null) {
                                    state.abort(500);
                                    result.failFromRuntime(terminalFailure);
                                } else result.completeFromRuntime(value);
                            });
                            if (externalStream) transport.submit(flush, denied);
                            else flush.run();
                            return;
                        }
                        synchronized (state) { state.busy = false; }
                        result.completeFromRuntime(value);
                    } catch (Throwable failure) {
                        synchronized (state) { state.busy = false; }
                        state.abort(operationFailureStatus(failure, requestBodyRead));
                        SourceBoundaryTrace.record(failure, "native:http", state.requestId(), "I/O");
                        result.failFromRuntime(failure);
                        if (failure instanceof VirtualMachineError fatal) throw fatal;
                        if (failure instanceof ThreadDeath fatal) throw fatal;
                        if (failure instanceof LinkageError fatal) throw fatal;
                    } finally {
                        if (lease != null) lease.producerRetired();
                        CorePerf.end(CorePerf.HTTP_IO_WORK, workPerf);
                    }
                });
            } catch (RuntimeException failure) {
                if (lease != null) lease.producerRetired();
                synchronized (state) { state.busy = false; }
                state.abort(500);
                result.failFromRuntime(failure);
            }
            return result;
        }
    }

    // NativeHttp.readChunk uses Long; OutboundHttpRequest.Body.readChunk uses
    // Integer. Both carry exact unsigned octets. Do not coerce arbitrary Number
    // implementations or truncate floating-point values at the transport boundary.
    static byte[] byteBuffer(List<?> values, int maximum) {
        if (values.size() > maximum) throw new IllegalArgumentException("byte buffer too large");
        byte[] bytes = new byte[values.size()];
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            long number;
            if (value instanceof Long wide) number = wide;
            else if (value instanceof Integer narrow) number = narrow;
            else throw new IllegalArgumentException("HTTP bytes must be integers in 0..255");
            if (number < 0 || number > 255) throw new IllegalArgumentException("HTTP bytes must be integers in 0..255");
            bytes[i] = (byte) number;
        }
        return bytes;
    }

    private static void validateStatus(int status) { if (status < 200 || status > 599) throw new IllegalArgumentException("status must be 200..599"); }
    static List<String> segments(String path) {
        if (path == null || !path.startsWith("/")) throw new IllegalArgumentException("expected origin-form path");
        if (path.equals("/")) return List.of();
        String[] parts = path.substring(1).split("/", -1);
        if (parts.length > 128) throw new IllegalArgumentException("too many path segments");
        for (int i = 0; i < parts.length; i++) parts[i] = decode(parts[i], false);
        return List.of(parts);
    }

    /** Whether {@link #decode} would return {@code text} itself. */
    private static boolean plain(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32 || c > 126 || c == '%' || c == '+' || c == '\\') return false;
        }
        return true;
    }
    static String decode(String text, boolean form) {
        if (plain(text)) return text;
        // URLDecoder preserves invalid UTF-8 by replacement; round-trip through a strict decoder instead.
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < text.length();) {
            char c = text.charAt(i++);
            if (c == '%') {
                if (i + 1 >= text.length()) throw new IllegalArgumentException("malformed percent escape");
                int hi = Character.digit(text.charAt(i++), 16), lo = Character.digit(text.charAt(i++), 16);
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("malformed percent escape");
                bytes.write((hi << 4) | lo);
            } else {
                String literal;
                if (Character.isHighSurrogate(c) && i < text.length() && Character.isLowSurrogate(text.charAt(i))) {
                    literal = new String(new char[] {c, text.charAt(i++)});
                } else {
                    if (Character.isSurrogate(c)) throw new IllegalArgumentException("invalid Unicode surrogate");
                    literal = form && c == '+' ? " " : String.valueOf(c);
                }
                bytes.writeBytes(literal.getBytes(StandardCharsets.UTF_8));
            }
        }
        String result = utf8(bytes.toByteArray());
        if (result.chars().anyMatch(c -> c < 32 || c == 127 || c == '\\')) throw new IllegalArgumentException("invalid request character");
        return result;
    }
    private static String utf8(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException invalid) { throw new IllegalArgumentException("invalid UTF-8", invalid); }
    }
    private static OresFuture<Void> rejectOnCarrier(CarrierHttpServer.Exchange exchange, int status) {
        return exchange.reject(status);
    }

    private static void reject(HttpExchange raw, int status) {
        if (raw instanceof CarrierHttpServer.Exchange exchange) {
            rejectOnCarrier(exchange, status);
            return;
        }
        announceClose(raw);
        try { raw.sendResponseHeaders(status, -1); } catch (IOException ignored) { } finally { raw.close(); }
    }
    /**
     * The JDK transport closes a connection whose request body was not read to its end, because
     * drainAmount is 1, but it does not say so. A client that reuses the connection at that
     * moment loses its next request.
     */
    private static void announceClose(HttpExchange raw) {
        if (raw instanceof CarrierHttpServer.Exchange) return;
        String length = raw.getRequestHeaders().getFirst("Content-Length");
        if (raw.getRequestHeaders().containsKey("Transfer-Encoding") || length != null && !length.trim().equals("0"))
            raw.getResponseHeaders().set("Connection", "close");
    }
    @Override public void close() {
        List<AutoCloseable> owned = new ArrayList<>();
        synchronized (this) {
            if (closed) return;
            closed = true;
            owned.addAll(servers);
            for (Handler pool : pools) owned.add(pool::stopPool);
            pools.clear();
        }
        // One failing listener must not leave the others, or the executors, running.
        Throwable firstFailure = null;
        for (AutoCloseable resource : owned) {
            try { resource.close(); }
            catch (Throwable failure) { firstFailure = CleanupFailurePrecedence.merge(firstFailure, failure); }
        }
        if (localTimers != null) localTimers.close();
        origins.close();
        io.shutdownNow(); transfers.clear();
        if (firstFailure != null) CleanupFailurePrecedence.throwUnchecked(firstFailure);
    }
}
