package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Trusted host boundary for an offline-emitted source root and actor classes.
 * The launcher creates one VM, one root task scope and one actor runtime.
 * Its caller thread drains bounded stdout records; no dedicated output
 * thread or guest interpreter is created here. HTTP transport is the
 * existing NativeHttp provider, with a separately authenticated listener.
 *
 * <p>With {@code --actor-control-service=NAME} or {@code --actor-control-socket=PATH}
 * the caller thread also serves {@code atto-deploy}, which can then change the
 * code of the program's worker pools while they run. With
 * {@code --actor-control-store=DIRECTORY} as well, the program starts again on
 * the versions that were promoted.</p>
 */
public final class CompiledHttpGuest {
    @FunctionalInterface
    public interface Installer {
        ActorRuntime.ActorCodeExecutor install(SharedCodeImageStore store, NativeHttp http);
    }

    public record ActorDescriptor(String name, String type, ActorRuntime.ActorKind kind, Installer installer) {
        public ActorDescriptor {
            Objects.requireNonNull(name);
            Objects.requireNonNull(type);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(installer);
            if (name.isBlank() || type.isBlank() || kind == ActorRuntime.ActorKind.UNTRUSTED)
                throw new IllegalArgumentException("invalid compiled HTTP actor descriptor");
        }
    }

    @FunctionalInterface
    public interface RootFactory {
        OresScheduler.Task<Integer> create(CompiledHttpGuest host);
    }

    private record Registration(ActorDescriptor descriptor, ActorRuntime.ActorCodeExecutor code) { }
    private record OutputLine(String text, OresFuture<Object> receipt) { }

    private final OresScheduler root;
    private final NativeHttp http;
    private final Map<String, Registration> actors;
    // The launcher drains this bounded FIFO. A synchronous helper can enqueue
    // several records in one turn without ever parking a VM carrier on stdout.
    private final ArrayBlockingQueue<OutputLine> output = new ArrayBlockingQueue<>(1024);

    private CompiledHttpGuest(OresScheduler root, NativeHttp http,
                              SharedCodeImageStore images, List<ActorDescriptor> descriptors) {
        this.root = root;
        this.http = http;
        http.actorOutput = text -> enqueue(text, null);
        Map<String, Registration> registered = new LinkedHashMap<>();
        for (ActorDescriptor descriptor : descriptors) {
            ActorRuntime.ActorCodeExecutor code = Objects.requireNonNull(
                    descriptor.installer().install(images, http));
            if (!code.codeImage().compiled())
                throw new IllegalArgumentException("compiled root requires a source-free actor image");
            if (registered.putIfAbsent(descriptor.name(), new Registration(descriptor, code)) != null)
                throw new IllegalArgumentException("duplicate compiled actor registration " + descriptor.name());
        }
        actors = Map.copyOf(registered);
    }

    /** Serves atto-deploy between two lines of output. Each worker pool is a cohort with the name of its actor. */
    private static final class Control implements AutoCloseable {
        private static final String SOCKET = "--actor-control-socket=", SERVICE = "--actor-control-service=", STORE = "--actor-control-store=",
                TRUST = "--actor-control-trust=";
        private static final Duration DRAIN = Duration.ofSeconds(5), CONFIRM = Duration.ofSeconds(10);
        private static final long PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

        private final AttoDeployEndpointV1 endpoint;
        private final NativeHttp http;
        private final SharedCodeImageStore images;
        private long last = System.nanoTime() - PAUSE_NANOS;
        private boolean broken;

        private Control(AttoDeployEndpointV1 endpoint, NativeHttp http, SharedCodeImageStore images) {
            this.endpoint = endpoint;
            this.http = http;
            this.images = images;
            http.poolOpened = this::offer;
        }

        static boolean isOption(String argument) {
            return argument.startsWith(SOCKET) || argument.startsWith(SERVICE) || argument.startsWith(STORE) || argument.startsWith(TRUST);
        }

        /** Before any actor runs, so that a program that was asked to listen for an operator does, or does not start. */
        static Control open(List<String> options, Class<?> program, NativeHttp http, SharedCodeImageStore images) throws IOException {
            if (options.isEmpty()) return null;
            List<String> stores = options.stream().filter(option -> option.startsWith(STORE)).toList(),
                    trusts = options.stream().filter(option -> option.startsWith(TRUST)).toList(),
                    sockets = options.stream().filter(option -> option.startsWith(SOCKET) || option.startsWith(SERVICE)).toList();
            if (sockets.size() != 1 || stores.size() > 1 || trusts.size() > 1)
                throw new IllegalArgumentException("a program has one actor control socket, and at most one store and one file of trusted keys for it");
            String option = sockets.getFirst(), value = option.substring(option.indexOf('=') + 1);
            AttoDeployEndpointV1 endpoint = option.startsWith(SOCKET) ? AttoDeployEndpointV1.open(Path.of(value))
                    : AttoDeployEndpointV1.openService(value);
            try {
                if (!trusts.isEmpty()) endpoint.trust(Path.of(trusts.getFirst().substring(TRUST.length())));
                if (!stores.isEmpty()) endpoint.keepPromoted(Path.of(stores.getFirst().substring(STORE.length())), build(program),
                        (int) CONFIRM.toMillis(), line -> System.err.println("actor control: " + line));
            } catch (IOException | RuntimeException failure) {
                endpoint.close();
                throw failure;
            }
            return new Control(endpoint, http, images);
        }

        /** Names and bytes of all classes next to the program's root, so a program that is compiled again without a change is the same build. */
        private static String build(Class<?> program) throws IOException {
            var source = program.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) throw new IOException("a store for promoted versions needs a program that runs from class files");
            Path files;
            try { files = Path.of(source.getLocation().toURI()); }
            catch (java.net.URISyntaxException | IllegalArgumentException unusable) { throw new IOException("cannot read the program's class files", unusable); }
            if (Files.isDirectory(files)) return digest(files);
            try (var jar = FileSystems.newFileSystem(files)) { return digest(jar.getPath("/")); }
        }

        private static String digest(Path root) throws IOException {
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
            Map<String, Path> classes = new TreeMap<>();
            try (var walk = Files.walk(root)) {
                for (Path file : walk.filter(file -> file.toString().endsWith(".class")).toList())
                    classes.put(root.relativize(file).toString().replace(java.io.File.separatorChar, '/'), file);
            }
            for (var file : classes.entrySet()) {
                byte[] bytes = Files.readAllBytes(file.getValue());
                digest.update((file.getKey() + "\n" + bytes.length + "\n").getBytes(StandardCharsets.UTF_8));
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        /** Returns soon. Does nothing if it was called a moment ago, so that it does not slow output down. */
        void poll() {
            if (broken || System.nanoTime() - last < PAUSE_NANOS) return;
            try {
                endpoint.poll(0);
            } catch (IOException | RuntimeException failure) {
                broken = true; // the program itself goes on
                System.err.println("actor control stopped: " + failure);
            }
            last = System.nanoTime();
        }

        /**
         * Runs where the program makes the pool, which then has no worker yet. With a store this waits for the
         * disk, and for a stored version to load: the first worker has to start on the right code.
         */
        private void offer(NativeHttp.Handler pool) {
            String type = pool.actorType(), name = type.substring(type.lastIndexOf('.') + 1);
            var target = new AttoPoolDeployTargetV1(http, pool, images, DRAIN);
            for (int at = 1; at <= AttoDeployEndpointV1.MAXIMUM_TARGETS; at++) {
                if (endpoint.add(at == 1 ? name : name + "-" + at, type, target)) return;
            }
            System.err.println("actor control cannot offer another pool of " + type);
        }

        /** The program ended well, so its versions may start again. */
        void confirm() { endpoint.confirmStart(); }

        @Override public void close() throws IOException { endpoint.close(); }
    }

    /** The supplied launcher options grant listener authority, never guest I/O arguments. */
    static RuntimePermissions listenerPermissions(String[] arguments) {
        RuntimePermissions.Builder permissions = new RuntimePermissions.Builder();
        Set<String> seen = new java.util.HashSet<>();
        for (String argument : arguments) {
            String scope;
            if (argument.startsWith("--allow-net-listen="))
                scope = argument.substring("--allow-net-listen=".length());
            else if (argument.startsWith("--allow-net="))
                scope = argument.substring("--allow-net=".length());
            else throw new IllegalArgumentException("unsupported compiled HTTP launcher option");
            if (!scope.matches("(127\\.0\\.0\\.1|\\[::1\\]):[0-9]{1,5}") || !seen.add(scope))
                throw new IllegalArgumentException("invalid or duplicate compiled listener grant");
            String portText = scope.substring(scope.lastIndexOf(':') + 1);
            int port = Integer.parseInt(portText);
            if (port > 65535 || !Integer.toString(port).equals(portText))
                throw new IllegalArgumentException("invalid compiled listener port");
            permissions.allow(RuntimePermissions.Permission.NET, scope);
        }
        return permissions.build();
    }

    public static int run(String[] arguments, List<ActorDescriptor> actors, RootFactory root) throws Exception {
        return run(arguments, actors, root, System.out);
    }

    static int run(String[] arguments, List<ActorDescriptor> descriptors, RootFactory factory,
                   PrintStream stdout) throws Exception {
        Objects.requireNonNull(factory);
        Objects.requireNonNull(stdout);
        List<String> control = new ArrayList<>(), grants = new ArrayList<>();
        for (String argument : arguments) (Control.isOption(argument) ? control : grants).add(argument);
        RuntimePermissions permissions = listenerPermissions(grants.toArray(String[]::new));
        // The closed source root can use stdout, spawn its compiled actors
        // and listen under the separately checked exact operator scope. No
        // host interop, filesystem, process-run, or outbound connect bridge.
        IsolatePolicy policy = new IsolatePolicy(
                Set.of(IsolatePolicy.Capability.STDOUT, IsolatePolicy.Capability.ACTOR_SPAWN,
                        IsolatePolicy.Capability.SHARED_MEMORY, IsolatePolicy.Capability.NETWORK),
                512L * 1024 * 1024, 8192, Duration.ofMinutes(10), false);
        JavaPoolReceipt.Layout layout = JavaPoolReceipt.Layout.read(System.getenv());
        try (JavaPoolReceipt receipt = layout == null || layout.receipt() == null ? null : new JavaPoolReceipt(layout)) {
            int status;
            try (SharedCodeImageStore images = new SharedCodeImageStore();
                 OresVM vm = layout == null ? OresVM.create(Runnable::run) : OresVM.createCompiled(layout, receipt)) {
            ActorRuntime actors = vm.createActorRuntime(policy, layout == null ? ActorRuntime.DispatcherConfig.defaults() : layout.actorConfig(),
                    ActorRuntime.TurnExecutor.direct());
            try (NativeHttp transport = new NativeHttp(actors, permissions, vm);
                 Control operator = Control.open(control, factory.getClass(), transport, images)) {
                CompiledHttpGuest host = new CompiledHttpGuest(vm.rootScheduler(), transport, images,
                        List.copyOf(descriptors));
                TaskScope scope = vm.rootScheduler().newTaskScope();
                TaskHandle<Integer> root = scope.startTask(factory.create(host));
                scope.seal();
                try {
                    while (!root.getDone().isDone() || !host.output.isEmpty()) {
                        OutputLine line = host.output.poll(25, TimeUnit.MILLISECONDS);
                        if (operator != null) operator.poll();
                        if (line == null) continue;
                        stdout.println(line.text());
                        if (stdout.checkError()) {
                            if (line.receipt() == null) throw new IllegalStateException("stdout write failed");
                            line.receipt().failFromRuntime(new IllegalStateException("stdout write failed"));
                        } else if (line.receipt() != null) {
                            line.receipt().completeFromRuntime(null);
                        }
                    }
                    scope.getDone().get();
                    if (!scope.cleanupFailures().get().isEmpty())
                        throw new IllegalStateException("compiled root physical cleanup failed");
                    status = switch (root.getDone().get()) {
                        case TaskHandle.Success<Integer> success -> success.value();
                        case TaskHandle.Cancelled<Integer> cancelled ->
                                throw new IllegalStateException("compiled root cancelled: " + cancelled.reason());
                        case TaskHandle.Failed<Integer> failed -> propagate(failed.failure());
                    };
                    if (operator != null && status == 0) operator.confirm();
                } finally {
                    if (!root.getDone().isDone()) {
                        scope.cancel("compiled root host interrupted");
                        OutputLine line;
                        while ((line = host.output.poll()) != null)
                            if (line.receipt() != null)
                                line.receipt().failFromRuntime(new IllegalStateException("compiled root host closed"));
                        scope.getDone().get(5, TimeUnit.SECONDS);
                    }
                }
            }
            } catch (Exception | Error failure) {
                if (receipt != null) {
                    try { receipt.write(false); }
                    catch (java.io.IOException receiptFailure) { failure.addSuppressed(receiptFailure); }
                }
                throw failure;
            }
            if (receipt != null) receipt.write(true);
            return status;
        }
    }

    private static int propagate(Throwable failure) throws Exception {
        Throwable cause = OresFuture.unwrap(failure);
        if (cause instanceof Exception checked) throw checked;
        if (cause instanceof Error error) throw error;
        throw new IllegalStateException("compiled root failed", cause);
    }

    private void requireRoot() {
        if (OresScheduler.current() != root || ActorRuntime.inActorExecution())
            throw new SecurityException("compiled guest operation belongs to the authenticated root scheduler");
    }

    public NativeHttp.Server listen(String host, long port, long capacity, long bodyLimit, long deadline) {
        requireRoot();
        return http.listen(host, Math.toIntExact(port), Math.toIntExact(capacity), Math.toIntExact(bodyLimit),
                Math.toIntExact(deadline));
    }

    public NativeHttp.Handler handler(String name) {
        requireRoot();
        Registration registration = actors.get(name);
        if (registration == null) throw new IllegalArgumentException("unknown compiled HTTP actor " + name);
        return http.handler(registration.code(), registration.descriptor().type(), registration.descriptor().kind());
    }

    /** Emitted for closed, typed nominal layouts. No source evaluation or reflection. */
    public interface SnapshotValue {
        Object freeze(Snapshot snapshot, int depth);
    }

    public static final class Snapshot {
        private final NativeHttp.Server server;
        private final java.util.IdentityHashMap<Object, Object> copies = new java.util.IdentityHashMap<>();
        private int remaining = 65_536;

        private Snapshot(NativeHttp.Server server) { this.server = server; }

        /** Copy the configuration once, before any lane can start. A pending
         * entry denotes a cycle. Identities of checked HTTP resources survive. */
        @SuppressWarnings("unchecked")
        public <T> T freeze(T value, int depth) {
            if (depth > 64 || --remaining < 0)
                throw new IllegalArgumentException("HTTP dispatcher snapshot exceeds bounds");
            if (value instanceof String || value instanceof Boolean || value instanceof Long
                    || value == server || value instanceof NativeHttp.Handler handler && server.ownsHandler(handler))
                return value;
            if (copies.containsKey(value)) {
                Object copy = copies.get(value);
                if (copy == null) throw new IllegalArgumentException("cyclic HTTP dispatcher configuration");
                return (T) copy;
            }
            copies.put(value, null);
            Object copy;
            if (value instanceof SnapshotValue record) {
                copy = record.freeze(this, depth);
            } else if (value instanceof List<?> sequence && sequence.size() <= remaining) {
                var elements = new ArrayList<>(sequence.size());
                for (Object item : sequence) elements.add(freeze(item, depth + 1));
                copy = List.copyOf(elements);
            } else throw new IllegalArgumentException("unsupported HTTP dispatcher configuration");
            copies.put(value, copy);
            return (T) copy;
        }
    }

    public <T extends SnapshotValue> OresFuture<Object> serve(NativeHttp.Server server, T target, int lanes,
            java.util.function.BiFunction<T, NativeHttp.Exchange, OresScheduler.Task<Object>> dispatch) {
        requireRoot();
        if (!server.ownedBy(http)) throw new SecurityException("foreign compiled HTTP server");
        T frozen = new Snapshot(server).freeze(target, 0);
        return server.serve(lanes, exchange -> root.start(dispatch.apply(frozen, exchange)));
    }

    /** Physically settle the source print on its root future without parking a carrier. */
    public OresFuture<Object> line(String text) {
        requireRoot();
        OresFuture<Object> receipt = new OresFuture<>(() -> false, () -> { });
        enqueue(text, receipt);
        return receipt;
    }

    public void emit(String text) {
        requireRoot();
        enqueue(text, null);
    }

    private void enqueue(String text, OresFuture<Object> receipt) {
        Objects.requireNonNull(text);
        if (text.length() > 8192) throw new IllegalArgumentException("compiled stdout line exceeds bounded size");
        if (!output.offer(new OutputLine(text, receipt)))
            throw new IllegalStateException("compiled stdout queue full");
    }
}
