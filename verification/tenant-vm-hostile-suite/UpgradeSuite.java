import dev.atto.tenancy.ActorTypes;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantUpgrade;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmException;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hot upgrade of a running tenant, from Java. The guests are versions of {@code shop.atto} of
 * {@code tests/tenant-vm/lowered/typed} in atto-source.llvm. What the core does in every case is tested there.
 */
public final class UpgradeSuite {
    private static final int CART = 0;
    private static final Duration PATIENCE = Duration.ofSeconds(20);

    private record Built(TenantGuest guest, ActorTypes types) {}

    private static Built load(TenantVmHost host, Path guests, String name) throws IOException {
        Path folder = guests.resolve(name);
        String manifest = Files.readString(folder.resolve("manifest.json")), sha256 = field(manifest, "sha256");
        return new Built(host.loadGuest(folder.resolve(field(manifest, "library")), sha256, GuestTrust.REVIEWED),
                host.readActorTypes(Files.readString(folder.resolve("actors.json")), sha256));
    }

    private static String field(String manifest, String name) {
        Matcher found = Pattern.compile("\"" + name + "\": \"([^\"]+)\"").matcher(manifest);
        if (!found.find()) throw new IllegalArgumentException("the manifest has no " + name);
        return found.group(1);
    }

    private static void same(Object got, Object want) {
        if (!got.equals(want)) throw new AssertionError("got " + got + ", want " + want);
    }

    private static void refused(TenantVm vm, TenantGuest next, TenantVmStatus status, int kind) {
        try {
            vm.upgrade(next, PATIENCE);
        } catch (TenantVmException refused) {
            same(refused.status(), status);
            same(refused.kind(), kind);
            return;
        }
        throw new AssertionError("the upgrade was allowed, want " + status);
    }

    private static byte[] add(ActorTypes types, String item, int count) {
        return types.message(CART, "{\"item\": \"" + item + "\", \"count\": " + count + "}");
    }

    private static String ask(ActorTypes types, TenantActor cart, String item, int count) {
        TenantActor.Turn turn = cart.callAsync(add(types, item, count)).join();
        return turn.status() == TenantVmStatus.OK ? types.reply(CART, turn.reply()) : turn.status().toString();
    }

    private static TenantActor cart(TenantVm vm, ActorTypes types) {
        TenantActor cart = vm.spawn(CART);
        same(cart.call(types.arguments(CART, "[100]"), 0).status(), TenantVmStatus.OK);
        return cart;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("usage: TENANT_VM_LIBRARY GUESTS_FOLDER");
        Path guests = Path.of(args[1]);
        try (TenantVmHost host = new TenantVmHost(Path.of(args[0]).toAbsolutePath(), 4, 8)) {
            Built built = load(host, guests, "atto_typed_shop");
            TenantGuest shop = built.guest(), next = load(host, guests, "atto_typed_shop_next").guest();
            TenantGuest otherState = load(host, guests, "atto_typed_shop_state").guest();
            Built otherMessage = load(host, guests, "atto_typed_shop_message");
            ActorTypes types = built.types();
            try (TenantVm vm = host.open("shop", shop, Duration.ofSeconds(5));
                    TenantVm neighbour = host.open("neighbour", shop, Duration.ofSeconds(5))) {
                TenantActor cart = cart(vm, types), otherCart = cart(neighbour, types);
                same(ask(types, cart, "tea", 2), "{\"kinds\":2,\"count\":102,\"last\":\"tea\"}");

                refused(vm, otherState, TenantVmStatus.STATE_CHANGED, CART);
                same(ask(types, cart, "", 0), "{\"kinds\":3,\"count\":102,\"last\":\"tea\"}");

                same(vm.upgrade(next, PATIENCE), new TenantUpgrade(2, 1, 0));
                next.close(); // the tenant keeps what it runs
                same(ask(types, cart, "jam", 1), "{\"kinds\":4,\"count\":1103,\"last\":\"teajam\"}");
                same(ask(types, cart, "no", -1), "ACTOR_RESTARTED");
                same(ask(types, cart, "", 0), "{\"kinds\":5,\"count\":2103,\"last\":\"teajam\"}");

                // Back, with messages on their way.
                List<CompletableFuture<TenantActor.Turn>> sent = new ArrayList<>();
                for (int i = 0; i < 50; ++i) sent.add(cart.callAsync(add(types, "", 1)));
                same(vm.upgrade(shop, PATIENCE), new TenantUpgrade(3, 1, 0));
                for (CompletableFuture<TenantActor.Turn> turn : sent) same(turn.join().status(), TenantVmStatus.OK);
                String end = ask(types, cart, "", 0);
                if (!end.startsWith("{\"kinds\":56,")) throw new AssertionError(end);

                // A version with another Add. The old code finishes the old ones, and then only new ones are taken.
                sent.clear();
                for (int i = 0; i < 50; ++i) sent.add(cart.callAsync(add(types, "", 1)));
                same(vm.upgrade(otherMessage.guest(), PATIENCE), new TenantUpgrade(4, 1, 0));
                for (CompletableFuture<TenantActor.Turn> turn : sent) same(turn.join().status(), TenantVmStatus.OK);
                same(ask(types, cart, "", 0), "INTERFACE_CHANGED");
                byte[] gift = otherMessage.types().message(CART, "{\"gift\": true, \"item\": \"\", \"count\": 0}");
                end = otherMessage.types().reply(CART, cart.callAsync(gift).join().reply());
                if (!end.startsWith("{\"kinds\":107,")) throw new AssertionError(end);

                // Another tenant still has the code it was opened with.
                same(ask(types, otherCart, "tea", 2), "{\"kinds\":2,\"count\":102,\"last\":\"tea\"}");

                vm.kill();
                vm.waitClosed();
                try {
                    vm.upgrade(shop, PATIENCE);
                    throw new AssertionError("a tenant that has ended was upgraded");
                } catch (TenantVmException gone) {
                    same(gone.kind(), -1);
                }
            }
        }
        System.out.println("UPGRADE_SUITE_PASS");
    }
}
