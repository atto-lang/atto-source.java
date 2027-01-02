package dev.oreslang.runtime;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    private static final Duration POOL_DRAIN = Duration.ofSeconds(5);

    private final OresScheduler root;
    private final NativeHttp http;
    private final Map<String, Registration> actors;
    private final ArrayBlockingQueue<OutputLine> output = new ArrayBlockingQueue<>(1);

    private CompiledHttpGuest(OresScheduler root, NativeHttp http,
                              SharedCodeImageStore images, List<ActorDescriptor> descriptors) {
        this.root = root;
        this.http = http;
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

    /** Each worker pool is a cohort with the name of its actor. */
    private static void offerPools(CompiledControl control, NativeHttp http, SharedCodeImageStore images) {
        // Runs where the program makes the pool, which then has no worker yet.
        http.poolOpened = pool -> {
            String type = pool.actorType();
            control.offer(type.substring(type.lastIndexOf('.') + 1), type, new AttoPoolDeployTargetV1(http, pool, images, POOL_DRAIN));
        };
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

    /** One exact {@code IPv4:port} that the program may connect to. Listener grants never allow a connect. */
    private static void allowConnect(RuntimePermissions.Builder permissions, String argument) {
        String endpoint = OriginClient.endpoint(argument.substring("--allow-net-connect=".length()));
        if (endpoint == null) throw new IllegalArgumentException("invalid compiled connect grant");
        permissions.allow(RuntimePermissions.Permission.NET, endpoint);
    }

    public static int run(String[] arguments, List<ActorDescriptor> actors, RootFactory root) throws Exception {
        return run(arguments, actors, root, System.out);
    }

    static int run(String[] arguments, List<ActorDescriptor> descriptors, RootFactory factory,
                   PrintStream stdout) throws Exception {
        Objects.requireNonNull(factory);
        Objects.requireNonNull(stdout);
        List<String> control = new ArrayList<>(), grants = new ArrayList<>();
        RuntimePermissions.Builder connect = new RuntimePermissions.Builder();
        for (String argument : arguments) {
            if (argument.startsWith("--allow-net-connect=")) allowConnect(connect, argument);
            else (CompiledControl.isOption(argument) && !CompiledControl.isOrdinaryOption(argument) ? control : grants).add(argument);
        }
        RuntimePermissions permissions = listenerPermissions(grants.toArray(String[]::new));
        // The closed source root can use stdout, spawn its compiled actors
        // and listen under the separately checked exact operator scope. No
        // host interop, filesystem or process-run bridge. Outbound connects
        // need their own exact grant.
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
                 CompiledControl operator = CompiledControl.open(control, factory.getClass())) {
                transport.grantConnect(connect.build());
                if (operator != null) offerPools(operator, transport, images);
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
                            line.receipt().failFromRuntime(new IllegalStateException("stdout write failed"));
                        } else {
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

    public NativeHttp.Server listenProxy(String host, long port, long capacity, long bodyLimit, long deadline) {
        requireRoot();
        return http.listenProxy(host, Math.toIntExact(port), Math.toIntExact(capacity), Math.toIntExact(bodyLimit),
                Math.toIntExact(deadline));
    }

    /** Null on success, otherwise the ordinary error of the refused configuration. */
    public GuestErrorValue configurePool(String url, long connections, long waiters, long idle, long age, long timeout) {
        requireRoot();
        try {
            http.origins().configure(url, connections, waiters, idle, age, timeout);
            return null;
        } catch (GuestOrdinaryThrow refused) { return refused.error(); }
    }

    public NativeHttp.Handler handler(String name) {
        requireRoot();
        Registration registration = actors.get(name);
        if (registration == null) throw new IllegalArgumentException("unknown compiled HTTP actor " + name);
        return http.handler(registration.code(), registration.descriptor().type(), registration.descriptor().kind());
    }

    /** One diagnostic line. Unlike a print it never makes the guest wait. */
    public static void log(String text) {
        System.out.println(text.length() > 8192 ? text.substring(0, 8192) : text);
    }

    /** Physically settle the source print on its root future without parking a carrier. */
    public OresFuture<Object> line(String text) {
        requireRoot();
        Objects.requireNonNull(text);
        if (text.length() > 8192) throw new IllegalArgumentException("compiled stdout line exceeds bounded size");
        OresFuture<Object> receipt = new OresFuture<>(() -> false, () -> { });
        if (!output.offer(new OutputLine(text, receipt)))
            throw new IllegalStateException("compiled root already has a pending output line");
        return receipt;
    }
}
