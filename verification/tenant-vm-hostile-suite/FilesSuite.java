import dev.atto.tenancy.ActorTypes;
import dev.atto.tenancy.FileGrant;
import dev.atto.tenancy.FileScopes;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantFiles;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmException;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import dev.atto.tenancy.ValueRefusedException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tenants that read and write files, run from Java. The guests are {@code copier.atto} and {@code copier_waits.atto} of
 * {@code tests/tenant-vm/lowered/typed} in atto-source.llvm: they copy a file, and where they cannot read it, they write the
 * reason instead. The first sends messages to the file service, and the second waits with {@code await}. What the service
 * itself refuses is tested there.
 */
public final class FilesSuite implements AutoCloseable {
    private static final int FILES = 0, COPIER = 1;
    private static final String SELF = "[{\"ActorRef\": 0}]";

    private final TenantVmHost host;
    private final TenantFiles service;
    private final TenantGuest guest;
    private final ActorTypes types;
    private final Path folder;
    /** Whether the guest is the one that waits. It has the service after its own actors, and no arguments. */
    private final boolean waits;
    private final int serviceKind, copierKind;

    private FilesSuite(Path core, Path guests, boolean waits) throws IOException {
        this.waits = waits;
        serviceKind = waits ? COPIER : FILES;
        copierKind = waits ? FILES : COPIER;
        Path built = guests.resolve(waits ? "atto_typed_copier_waits" : "atto_typed_copier");
        String manifest = Files.readString(built.resolve("manifest.json")), sha256 = field(manifest, "sha256");
        host = new TenantVmHost(core, 4, 100);
        guest = host.loadGuest(built.resolve(field(manifest, "library")), sha256, GuestTrust.REVIEWED);
        types = host.readActorTypes(Files.readString(built.resolve("actors.json")), sha256);
        service = new TenantFiles(host, 2);
        // Not in the temporary folder, whose path holds a link on macOS.
        folder = Files.createTempDirectory(Path.of("").toRealPath(), "files-suite-");
    }

    private static String field(String manifest, String name) {
        Matcher found = Pattern.compile("\"" + name + "\": \"([^\"]+)\"").matcher(manifest);
        if (!found.find()) throw new IllegalArgumentException("the manifest has no " + name);
        return found.group(1);
    }

    @Override
    public void close() {
        service.close();
        types.close();
        guest.close();
        host.close();
    }

    private static void same(Object got, Object want, String what) {
        if (!got.equals(want)) throw new AssertionError(what + " is " + got + ", want " + want);
    }

    /** A new folder with {@code in/a.txt}, which holds its name, and an empty folder {@code out}. */
    private Path root(String name) throws IOException {
        Path root = folder.resolve(name);
        Files.createDirectories(root.resolve("in"));
        Files.createDirectories(root.resolve("out"));
        Files.writeString(root.resolve("in/a.txt"), name);
        return root;
    }

    private final class Tenant implements AutoCloseable {
        final TenantVm vm;
        final TenantActor files, copier;

        Tenant(String name, FileGrant grant) {
            vm = host.open(name, guest, Duration.ofSeconds(5));
            files = service.open(vm, serviceKind, types, grant);
            copier = vm.spawn(copierKind);
            if (waits) return;
            same(copier.call(types.arguments(COPIER, SELF, List.of(files)), 0).status(), TenantVmStatus.OK, "the first message");
        }

        /** What the copy holds afterwards, or {@code -} if there is none. */
        String copy(Path root, String from) throws IOException {
            Path to = root.resolve("out/copy.txt");
            Files.deleteIfExists(to);
            byte[] message = types.message(copierKind, "{\"source\": \"" + from + "\", \"to\": \"out/copy.txt\"}");
            same(copier.call(message, 0).status(), TenantVmStatus.OK, "the copier");
            same(vm.waitIdle(Duration.ofSeconds(10)), true, "idle");
            return Files.exists(to) ? Files.readString(to) : "-";
        }

        @Override
        public void close() {
            files.close();
            copier.close();
            vm.close();
        }
    }

    private static FileGrant with(FileGrant all, int ceiling, FileScopes less) {
        FileScopes[] s = {all.host(), all.artifact(), all.launch(), all.tenant(), all.actor(), all.delegation()};
        s[ceiling] = less;
        return new FileGrant(all.root(), s[0], s[1], s[2], s[3], s[4], s[5], all.maxWrittenBytes());
    }

    private record Less(FileScopes scopes, String want) {}

    /** That each permission lands in the field with its name. */
    private void permissions() throws IOException {
        Path root = root("one");
        FileScopes everything = FileScopes.allow("*", "*");
        FileGrant all = new FileGrant(root, everything);
        try (Tenant tenant = new Tenant("all", all)) {
            same(tenant.copy(root, "in/a.txt"), "one", "a file");
            same(tenant.copy(root, "in/none.txt"), "not_found", "no file");
            same(tenant.copy(root, "../one/in/a.txt"), "invalid_path", "a path out of the root");
            same(tenant.files.stop(), TenantVmStatus.OK, "stop");
            same(tenant.copy(root, "in/a.txt"), "-", "without the service");
        }
        try (Tenant none = new Tenant("none", new FileGrant(root, FileScopes.NOTHING))) {
            same(none.copy(root, "in/a.txt"), "-", "without permission");
        }
        try (Tenant few = new Tenant("few", new FileGrant(root, everything, everything, everything, everything, everything, everything, 2))) {
            same(few.copy(root, "in/a.txt"), "-", "more than it may write");
        }
        List<Less> less = List.of(
                new Less(FileScopes.allow("in", "out"), "one"),
                new Less(FileScopes.allow("out", "*"), "permission_denied"),
                new Less(FileScopes.allow("*", "in"), "-"),
                new Less(everything.withDenyRead("in"), "permission_denied"),
                new Less(everything.withDenyWrite("out"), "-"));
        for (int i = 0; i < less.size(); ++i) {
            for (int ceiling = 0; ceiling < 6; ++ceiling) {
                try (Tenant tenant = new Tenant("less." + i + "." + ceiling, with(all, ceiling, less.get(i).scopes))) {
                    same(tenant.copy(root, "in/a.txt"), less.get(i).want, "ceiling " + ceiling + " with " + less.get(i).scopes);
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

    private void refusals() throws IOException {
        Path root = root("refusals");
        FileGrant all = new FileGrant(root, FileScopes.allow("*", "*"));
        try (TenantVm vm = host.open("refusals", guest, Duration.ofSeconds(5)); TenantActor copier = vm.spawn(COPIER)) {
            same(refused(() -> service.open(vm, FILES, types, new FileGrant(root, FileScopes.allow("in\0", "*")))), "a text holds a NUL", "NUL");
            String wrong = refused(() -> service.open(vm, FILES, types, new FileGrant(root, FileScopes.allow("..", "*"))));
            same(wrong.endsWith("is not valid: Invalid argument"), true, wrong);
            String missing = refused(() -> service.open(vm, FILES, types, new FileGrant(root.resolve("none"), FileScopes.NOTHING)));
            same(missing.contains("No such file"), true, missing);
            same(refused(() -> service.open(vm, COPIER, types, all)), "Copier does not receive ReadText", "another kind");
            same(refused(() -> types.arguments(COPIER, SELF, List.of())), "init[0]: there is no target 0", "nobody");
            String other = refused(() -> types.arguments(COPIER, SELF, List.of(copier)));
            same(other.contains("target 0 is a Copier"), true, other);
            vm.kill();
            vm.waitClosed();
            same(vm.waitIdle(Duration.ZERO), true, "idle after the end");
            try {
                service.open(vm, FILES, types, all);
                throw new AssertionError("a tenant that has ended got files");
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
                try {
                    Path root = root(name);
                    try (Tenant tenant = new Tenant(name, new FileGrant(root, FileScopes.allow("in", "out")))) {
                        for (int i = 0; i < 20; ++i) same(tenant.copy(root, "in/a.txt"), name, "its file");
                    }
                } catch (IOException | RuntimeException | AssertionError thrown) {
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
            Path folder;
            try (FilesSuite suite = new FilesSuite(core.toAbsolutePath(), guests, waits)) {
                folder = suite.folder;
                suite.permissions();
                if (!waits) suite.refusals();
                suite.manyAtOnce();
            }
            try (var made = Files.walk(folder)) {
                for (Path path : made.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("FILES_SUITE_PASS");
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 2) {
            System.err.println("usage: LIBTENANTVM GUESTS_FOLDER");
            System.exit(2);
        }
        runAll(Path.of(args[0]), Path.of(args[1]));
    }
}
