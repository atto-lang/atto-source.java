import dev.atto.tenancy.ActorTypes;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.HttpGrant;
import dev.atto.tenancy.HttpScopes;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantHttp;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmException;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import dev.atto.tenancy.ValueRefusedException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tenants that call web servers, run from Java. The guests are {@code relay.atto} and {@code relay_waits.atto} of
 * {@code tests/tenant-vm/lowered/typed} in atto-source.llvm: they get a page and tell another server, and where they cannot
 * get it, they tell the reason instead. The first sends messages to the web service, and the second waits with
 * {@code await http.get}.
 * Both servers are here. What the service itself refuses, and TLS, is tested there.
 */
public final class HttpSuite implements AutoCloseable {
    /** Whether the guest is the one that waits. It has the service after its own actors, and no arguments. */
    private final boolean waits;
    private final int httpKind, relayerKind;
    private final TenantVmHost host;
    private final TenantHttp service;
    private final TenantGuest guest;
    private final ActorTypes types;
    private final Server server = new Server();

    private HttpSuite(Path core, Path guests, boolean waits) throws IOException {
        this.waits = waits;
        httpKind = waits ? 1 : 0;
        relayerKind = 1 - httpKind;
        Path built = guests.resolve(waits ? "atto_typed_relay_waits" : "atto_typed_relay");
        String manifest = Files.readString(built.resolve("manifest.json")), sha256 = field(manifest, "sha256");
        host = new TenantVmHost(core, 4, 100);
        guest = host.loadGuest(built.resolve(field(manifest, "library")), sha256, GuestTrust.REVIEWED);
        types = host.readActorTypes(Files.readString(built.resolve("actors.json")), sha256);
        service = new TenantHttp(host, 2);
    }

    private static String field(String manifest, String name) {
        Matcher found = Pattern.compile("\"" + name + "\": \"([^\"]+)\"").matcher(manifest);
        if (!found.find()) throw new IllegalArgumentException("the manifest has no " + name);
        return found.group(1);
    }

    @Override
    public void close() throws IOException {
        server.listener.close();
        service.close();
        types.close();
        guest.close();
        host.close();
    }

    private static void same(Object got, Object want, String what) {
        if (!got.equals(want)) throw new AssertionError(what + " is " + got + ", want " + want);
    }

    /**
     * {@code /page/NAME} is a page that says NAME, and what is posted to {@code /seen/NAME} is kept. A guest that waits can
     * only get pages, so it asks for {@code /seen/NAME?WHAT}, with {@code -} for a space.
     */
    private static final class Server {
        final ServerSocket listener = new ServerSocket(0, 512, InetAddress.getLoopbackAddress());
        final Map<String, String> seen = new ConcurrentHashMap<>();

        Server() throws IOException {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    while (true) {
                        Socket socket = listener.accept();
                        Thread.ofPlatform().daemon().start(() -> serve(socket));
                    }
                } catch (IOException closed) {
                    // The suite is over.
                }
            });
        }

        String at(String path) {
            return "http://127.0.0.1:" + listener.getLocalPort() + path;
        }

        private void serve(Socket accepted) {
            try (Socket socket = accepted) {
                ByteArrayOutputStream got = new ByteArrayOutputStream();
                byte[] bytes = new byte[4096];
                String request;
                int end, length = 0;
                do {
                    int count = socket.getInputStream().read(bytes);
                    if (count < 0) return;
                    got.write(bytes, 0, count);
                    request = got.toString(StandardCharsets.ISO_8859_1);
                    if (request.charAt(0) == 0x16) return; // TLS, which this server has not
                    end = request.indexOf("\r\n\r\n");
                    Matcher found = Pattern.compile("\r\nContent-Length: ([0-9]+)").matcher(request);
                    if (end >= 0 && found.find() && found.start() <= end) length = Integer.parseInt(found.group(1));
                } while (end < 0 || request.length() < end + 4 + length);
                String path = request.split(" ")[1], page = "no such page";
                if (path.equals("/never")) {
                    socket.getInputStream().read(bytes); // until the caller hangs up
                    return;
                }
                if (path.startsWith("/page/")) page = path.substring(6);
                if (path.startsWith("/seen/")) {
                    String[] asked = path.substring(6).split("[?]");
                    seen.put(asked[0], asked.length > 1 ? asked[1].replace('-', ' ') : request.substring(end + 4));
                    page = "";
                }
                String answer = "HTTP/1.1 200 OK\r\nContent-Length: " + page.length() + "\r\n\r\n" + page;
                socket.getOutputStream().write(answer.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException hungUp) {
                // The caller has seen enough.
            }
        }
    }

    private final class Tenant implements AutoCloseable {
        final String name;
        final TenantVm vm;
        final TenantActor http, relayer;

        Tenant(String name, HttpGrant grant) {
            this.name = name;
            vm = host.open(name, guest, Duration.ofSeconds(5));
            http = service.open(vm, httpKind, types, grant);
            relayer = vm.spawn(relayerKind);
            if (waits) return;
            same(relayer.call(types.arguments(relayerKind, "[{\"ActorRef\": 0}]", List.of(http)), 0).status(), TenantVmStatus.OK, "the first message");
        }

        /** What the server then got, or {@code -} if nothing. */
        String relay(String from) {
            byte[] message = types.message(relayerKind, "{\"source\": \"" + from + "\", \"to\": \"" + server.at("/seen/" + name) + "\"}");
            same(relayer.call(message, 0).status(), TenantVmStatus.OK, "the relayer");
            same(vm.waitIdle(Duration.ofSeconds(20)), true, "idle");
            String got = server.seen.remove(name);
            return got == null ? "-" : got;
        }

        @Override
        public void close() {
            http.close();
            relayer.close();
            vm.close();
        }
    }

    private static HttpGrant with(HttpGrant all, int ceiling, HttpScopes less) {
        HttpScopes[] s = {all.host(), all.artifact(), all.launch(), all.tenant(), all.actor(), all.delegation()};
        s[ceiling] = less;
        return limited(s, all.maxOpen(), all.timeout(), all.maxBodyBytes());
    }

    private static HttpGrant limited(HttpScopes[] s, int maxOpen, Duration timeout, long maxBodyBytes) {
        return new HttpGrant(s[0], s[1], s[2], s[3], s[4], s[5], maxOpen, timeout, maxBodyBytes);
    }

    private static HttpGrant limited(HttpScopes s, int maxOpen, Duration timeout, long maxBodyBytes) {
        return limited(new HttpScopes[] {s, s, s, s, s, s}, maxOpen, timeout, maxBodyBytes);
    }

    private record Less(HttpScopes scopes, String want) {}

    /** That each permission lands in the field with its name. */
    private void permissions() {
        String page = server.at("/page/hello");
        HttpScopes here = HttpScopes.allow("127.0.0.1");
        HttpGrant all = new HttpGrant(here);
        try (Tenant tenant = new Tenant("all", all)) {
            same(tenant.relay(page), "200 hello", "a page");
            same(tenant.relay("http://10.0.0.1/"), "permission_denied", "another server");
            same(tenant.relay("ftp://127.0.0.1/"), "invalid_request", "another protocol");
            same(service.hasTls(), true, "TLS in the core");
            same(tenant.relay("https://127.0.0.1:" + server.listener.getLocalPort() + "/"), "tls", "a server without TLS");
            same(tenant.http.stop(), TenantVmStatus.OK, "stop");
            same(tenant.relay(page), "-", "without the service");
        }
        try (Tenant none = new Tenant("none", new HttpGrant(HttpScopes.NOTHING))) {
            same(none.relay(page), "-", "without permission");
        }
        try (Tenant hasty = new Tenant("hasty", limited(here, 4, Duration.ofMillis(200), 1 << 20))) {
            same(hasty.relay(server.at("/never")), "timeout", "no answer");
        }
        try (Tenant small = new Tenant("small", limited(here, 4, Duration.ofSeconds(10), 4))) {
            same(small.relay(page), "resource_limit", "a page that is too long");
            same(small.relay(server.at("/page/four")), "200 four", "a short page");
        }
        List<Less> less = List.of(
                new Less(HttpScopes.allow("a.com,127.0.0.1:" + server.listener.getLocalPort()), "200 hello"),
                new Less(HttpScopes.allow("*"), "-"), // public servers only
                new Less(HttpScopes.allow("127.0.0.1:1"), "-"),
                new Less(HttpScopes.NOTHING, "-"),
                new Less(here.withDeny("127.0.0.1"), "-"));
        for (int i = 0; i < less.size(); ++i) {
            for (int ceiling = 0; ceiling < 6; ++ceiling) {
                try (Tenant tenant = new Tenant("less." + i + "." + ceiling, with(all, ceiling, less.get(i).scopes))) {
                    same(tenant.relay(page), less.get(i).want, "ceiling " + ceiling + " with " + less.get(i).scopes);
                }
            }
        }
    }

    private static String refused(Runnable open) {
        try {
            open.run();
        } catch (ValueRefusedException refused) {
            return refused.getMessage();
        }
        throw new AssertionError("it was allowed");
    }

    private void refusals() {
        HttpScopes any = HttpScopes.allow("*");
        HttpGrant all = new HttpGrant(any);
        try (TenantVm vm = host.open("refusals", guest, Duration.ofSeconds(5))) {
            same(refused(() -> service.open(vm, httpKind, types, new HttpGrant(HttpScopes.allow("a.com\0.b.com")))), "a text holds a NUL", "NUL");
            String wrong = refused(() -> service.open(vm, httpKind, types, new HttpGrant(HttpScopes.allow("a.com,http://b.com"))));
            same(wrong, "\"http://b.com\" is no host, address or *", "a URL as a scope");
            String other = refused(() -> service.open(vm, relayerKind, types, all));
            same(other.contains("HttpCall"), true, other);
            for (HttpGrant never : List.of(limited(any, 4, Duration.ZERO, 1), limited(any, 0, Duration.ofSeconds(1), 1), limited(any, 4, Duration.ofSeconds(1), 0)))
                same(refused(() -> service.open(vm, httpKind, types, never)), "the grant allows no call at all", "a limit of 0");
            refused(() -> new TenantHttp(host, 1, Path.of("/none.pem")));
            vm.kill();
            vm.waitClosed();
            try {
                service.open(vm, httpKind, types, all);
                throw new AssertionError("a tenant that has ended got web servers");
            } catch (TenantVmException expected) {
                // as it should
            }
        }
    }

    private void manyAtOnce() throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int number = 0; number < 20; ++number) {
            String name = "many." + number;
            threads.add(Thread.ofPlatform().start(() -> {
                try (Tenant tenant = new Tenant(name, new HttpGrant(HttpScopes.allow("127.0.0.1")))) {
                    for (int i = 0; i < 20; ++i) same(tenant.relay(server.at("/page/" + name)), "200 " + name, "its page");
                } catch (RuntimeException | AssertionError thrown) {
                    failure.set(thrown);
                }
            }));
        }
        for (Thread thread : threads) thread.join();
        if (failure.get() != null) throw new AssertionError("one of many tenants", failure.get());
    }

    /** Throws if something is wrong. */
    static void runAll(Path core, Path guests) throws IOException, InterruptedException {
        for (boolean waits : new boolean[] {false, true}) {
            try (HttpSuite suite = new HttpSuite(core.toAbsolutePath(), guests, waits)) {
                suite.permissions();
                if (!waits) suite.refusals();
                suite.manyAtOnce();
            }
        }
        System.out.println("HTTP_SUITE_PASS");
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 2) {
            System.err.println("usage: LIBTENANTVM GUESTS_FOLDER");
            System.exit(2);
        }
        runAll(Path.of(args[0]), Path.of(args[1]));
    }
}
