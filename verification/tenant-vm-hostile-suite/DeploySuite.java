import dev.atto.tenancy.ActorTypes;
import dev.atto.tenancy.DeployOptions;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantDeploy;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmException;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import dev.atto.tenancy.ValueRefusedException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code atto deploy} for tenants, from Java. The guests are those of {@link UpgradeSuite}. This suite is the process, its
 * customers and the operator. What the core does in every case is tested in atto-source.llvm.
 */
public final class DeploySuite {
    private static final int CART = 0;

    private record Program(Path library, String sha256, String actors) {
        static Program read(Path guests, String name) throws IOException {
            Path folder = guests.resolve(name);
            String manifest = Files.readString(folder.resolve("manifest.json"));
            return new Program(folder.resolve(field(manifest, "\"library\": \"([^\"]+)\"")), field(manifest, "\"sha256\": \"([^\"]+)\""),
                    Files.readString(folder.resolve("actors.json")));
        }
        TenantGuest load(TenantVmHost host) {
            return host.loadGuest(library, sha256, GuestTrust.REVIEWED);
        }
    }

    private static String field(String text, String pattern) {
        Matcher found = Pattern.compile(pattern).matcher(text);
        if (!found.find()) throw new AssertionError(text + " has no " + pattern);
        return found.group(1);
    }

    private static void same(Object got, Object want) {
        if (!got.equals(want)) throw new AssertionError("got " + got + ", want " + want);
    }
    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    private static final class Customer {
        private final TenantVm vm;
        private final TenantActor cart;
        private final ActorTypes types;

        Customer(TenantVmHost host, TenantDeploy deploy, ActorTypes types, String name) {
            this.types = types;
            vm = deploy.open("shop", name, host.defaultLimits().withRestartBudget(1000).withRestartBackoffMs(0));
            cart = vm.spawn(CART);
            same(cart.call(types.arguments(CART, "[100]"), 0).status(), TenantVmStatus.OK);
        }

        /** Empty if its code failed. The newer version fails if the count is negative. */
        Optional<Long> add(int count) {
            TenantActor.Turn turn = cart.callAsync(types.message(CART, "{\"item\": \"\", \"count\": " + count + "}")).join();
            if (turn.status() == TenantVmStatus.ACTOR_RESTARTED) return Optional.empty();
            same(turn.status(), TenantVmStatus.OK);
            return Optional.of(Long.parseLong(field(types.reply(CART, turn.reply()), "\"count\":(-?[0-9]+)")));
        }

        /** The newer version adds 1000 each time. */
        boolean isNewer() {
            long before = add(0).orElseThrow(), added = add(0).orElseThrow() - before;
            check(added == 0 || added == 1000, "added " + added);
            return added == 1000;
        }
    }

    /** The {@code atto-deploy} command, as far as this suite needs it. */
    private record Operator(Path socket) {
        Map<String, String> ask(String request) throws IOException {
            try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(socket));
                ByteBuffer line = ByteBuffer.wrap(("atto-deploy-control/1\t" + request + "\n").getBytes(StandardCharsets.UTF_8));
                while (line.hasRemaining()) channel.write(line);
                String answer = new String(Channels.newInputStream(channel).readAllBytes(), StandardCharsets.UTF_8);
                check(answer.endsWith("end\n"), "an incomplete answer");
                List<String> lines = answer.lines().toList();
                Map<String, String> fields = new HashMap<>();
                fields.put("status", lines.getFirst().substring(lines.getFirst().lastIndexOf('\t') + 1));
                for (String each : lines.subList(1, lines.size() - 1)) {
                    String[] pair = each.split("\t", 2);
                    fields.put(pair[0], pair[1]);
                }
                return fields;
            }
        }
        Map<String, String> inspect() throws IOException {
            return ask("inspect");
        }
        Map<String, String> change(String verb, String rest) throws IOException {
            String id = ask("issue\tshop").get("operation").replace(':', '\t');
            return ask(verb + "\tshop\t" + id + "\t" + inspect().get("epoch") + rest);
        }
        Map<String, String> stage(Program program) throws IOException {
            return change("stage", "\t" + program.sha256() + "\t" + program.library());
        }
        Map<String, String> canary(Program program, Runnable meanwhile) throws IOException {
            same(stage(program).get("status"), "OK");
            same(change("canary-start", "\t2000,10000\t30,60000,0").get("status"), "OK");
            for (;;) {
                Map<String, String> now = inspect();
                if (!now.get("canary").equals("running") && !now.get("canary").equals("rolling-back")) return now;
                meanwhile.run();
            }
        }
    }

    private interface Work {
        void run(TenantVmHost host, TenantDeploy deploy, ActorTypes types, Operator operator) throws IOException;
    }

    /** A process that runs until the work ends. It starts on the older version, unless another was promoted. */
    private static void process(Path core, Path directory, Program shop, Work work) throws IOException {
        Path socket = directory.resolve("socket");
        Customer customer;
        DeployOptions options = DeployOptions.socket(socket).withStore(directory.resolve("store"), "one");
        try (TenantVmHost host = new TenantVmHost(core, 4, 100); TenantDeploy deploy = new TenantDeploy(host, options)) {
            try (TenantGuest guest = shop.load(host)) {
                same(deploy.offer("shop", guest), Optional.empty());
            }
            ActorTypes types = host.readActorTypes(shop.actors(), shop.sha256());
            AtomicBoolean stop = new AtomicBoolean();
            Executor thread = Thread.ofPlatform().name("deploy").daemon()::start;
            CompletableFuture<Void> poller = CompletableFuture.runAsync(() -> {
                while (!stop.get()) check(deploy.poll(Duration.ofMillis(50)), "the socket failed");
            }, thread);
            try {
                work.run(host, deploy, types, new Operator(socket));
            } finally {
                stop.set(true);
                poller.join();
            }
            customer = new Customer(host, deploy, types, "last");
        }
        check(!Files.exists(socket), "the socket is still there");
        check(customer.add(0).isPresent(), "the tenant did not go on without the endpoint");
        customer.vm.close();
    }

    private static void refused(Runnable action, String why) {
        try {
            action.run();
        } catch (ValueRefusedException refused) {
            check(refused.getMessage().contains(why), refused.getMessage());
            return;
        }
        throw new AssertionError("allowed, want: " + why);
    }

    private static int newer(List<Customer> customers) {
        return (int) customers.stream().filter(Customer::isNewer).count();
    }

    private static void rollOut(TenantVmHost host, TenantDeploy deploy, ActorTypes types, Operator operator, Program shop, Program next,
            Program otherState) throws IOException {
        List<Customer> customers = new ArrayList<>();
        for (int i = 0; i < 40; ++i) customers.add(new Customer(host, deploy, types, "customer-" + i));

        refused(() -> new TenantDeploy(host, DeployOptions.socket(operator.socket())), "another process");
        try (TenantGuest guest = shop.load(host)) {
            refused(() -> deploy.offer("shop", guest), "its name is taken");
        }
        try {
            deploy.open("other", "x", host.defaultLimits());
            throw new AssertionError("nobody offers this");
        } catch (TenantVmException unknown) {
            same(unknown.status(), TenantVmStatus.INVALID_ARGUMENT);
        }
        Map<String, String> answer = operator.stage(otherState);
        same(answer.get("status"), "INCOMPATIBLE");
        check(answer.get("reason").contains("keeps its state in another form"), answer.get("reason"));

        // By hand. Tenants that come later are treated like the others.
        same(operator.stage(next).get("status"), "OK");
        same(newer(customers), 0);
        answer = operator.change("traffic", "\t3000");
        int some = newer(customers);
        check(some > 2 && some < 25, some + " tenants");
        same(answer.get("on_candidate"), "" + some);
        for (int i = 40; i < 60; ++i) customers.add(new Customer(host, deploy, types, "customer-" + i));
        same(operator.inspect().get("on_candidate"), "" + newer(customers));
        same(operator.change("traffic", "\t0").get("status"), "OK");
        same(newer(customers), 0);
        same(operator.change("abort", "").get("status"), "OK");

        // A canary that fails, and one that does not.
        answer = operator.canary(next, () -> customers.forEach(customer -> customer.add(-1)));
        same(answer.get("canary") + " " + answer.get("stable"), "rolled-back host");
        same(newer(customers), 0);
        answer = operator.canary(next, () -> customers.forEach(customer -> customer.add(1)));
        same(answer.get("canary") + " " + answer.get("stable"), "promoted " + next.sha256());
        same(newer(customers), customers.size());
        customers.forEach(customer -> customer.vm.close());
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("usage: TENANT_VM_LIBRARY GUESTS_FOLDER");
        Path core = Path.of(args[0]).toAbsolutePath(), guests = Path.of(args[1]).toAbsolutePath();
        Program shop = Program.read(guests, "atto_typed_shop"), next = Program.read(guests, "atto_typed_shop_next");
        Program otherState = Program.read(guests, "atto_typed_shop_state");
        Path directory = Files.createTempDirectory(Path.of("/tmp"), "atto-java-deploy-"); // the path of a socket has to be short
        Path store = Files.createTempDirectory(directory, "s"); // private, like the one above
        Files.move(store, directory.resolve("store"));

        process(core, directory, shop, (host, deploy, types, operator) -> rollOut(host, deploy, types, operator, shop, next, otherState));
        process(core, directory, shop, (host, deploy, types, operator) -> {
            Customer customer = new Customer(host, deploy, types, "customer-1");
            check(customer.isNewer(), "the promoted version was forgotten");
            same(operator.inspect().get("unconfirmed_starts"), "1");
            check(deploy.started(), "the start was not written down");
            check(!operator.inspect().containsKey("unconfirmed_starts"), "the start was not confirmed");
            customer.vm.close();
        });
        try (var files = Files.walk(directory)) {
            for (Path file : files.toList().reversed()) Files.delete(file);
        }
        System.out.println("DEPLOY_SUITE_PASS");
    }
}
