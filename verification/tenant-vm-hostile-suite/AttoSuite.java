import dev.atto.tenancy.ActorTypes;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantUsage;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import dev.atto.tenancy.ValueRefusedException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The shared suite of compiled .atto actors (tests/tenant-vm/atto-suite in atto-source.llvm), run from a JVM. */
public final class AttoSuite {
    private static final int TENANTS = 20;

    /** {@code types} is null if the actors take plain integers. */
    private record Guest(TenantGuest loaded, ActorTypes types) {}
    private record Case(String name, Guest guest, int kind, Duration deadline, List<byte[]> messages, List<String> answers, String end) {}

    private final TenantVmHost host;
    private final AtomicInteger failures = new AtomicInteger();

    private AttoSuite(TenantVmHost host) {
        this.host = host;
    }

    private Guest load(Path folder, String name) throws IOException {
        Path guest = folder.resolve("atto_" + name);
        String manifest = Files.readString(guest.resolve("manifest.json"));
        String sha256 = field(manifest, "sha256");
        TenantGuest loaded = host.loadGuest(guest.resolve(field(manifest, "library")), sha256, GuestTrust.REVIEWED);
        Path actors = guest.resolve("actors.json");
        return new Guest(loaded, Files.exists(actors) ? host.readActorTypes(Files.readString(actors), sha256) : null);
    }
    private static String field(String manifest, String name) {
        Matcher found = Pattern.compile("\"" + name + "\": \"([^\"]+)\"").matcher(manifest);
        if (!found.find()) throw new IllegalArgumentException("no " + name + " in the manifest");
        return found.group(1);
    }

    private static byte[] message(ActorTypes types, int kind, String text) {
        if (text.equals("empty")) return new byte[0];
        if (text.startsWith("bytes:")) return new byte[Integer.parseInt(text.substring(6))];
        if (text.startsWith("hex:")) return HexFormat.of().parseHex(text, 4, text.length());
        if (types != null) return text.startsWith("init:") ? types.arguments(kind, text.substring(5)) : types.message(kind, text);
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(Long.parseLong(text)).array();
    }

    /** The table writes {@code GuestError} where Java writes {@code GUEST_ERROR}. A value is no such name. */
    private static String upper(String name) {
        return !isStatus(name) ? name : name.replaceAll("(?<=[a-z])(?=[A-Z])", "_").toUpperCase(Locale.ROOT);
    }

    private List<Case> readCases(Path folder, String path) throws IOException {
        List<Case> cases = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(path))) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            if (c.length != 7) throw new IllegalArgumentException("bad case: " + line);
            Guest guest = load(folder, c[1]);
            int kind = Integer.parseInt(c[2]);
            List<byte[]> messages = List.of(c[4].split(" ", -1)).stream().map(text -> message(guest.types, kind, text)).toList();
            List<String> answers = List.of(c[5].split(" ", -1)).stream().map(AttoSuite::upper).toList();
            if (messages.size() != answers.size()) throw new IllegalArgumentException("not one answer for each message: " + line);
            cases.add(new Case(c[0], guest, kind, Duration.ofMillis(Long.parseLong(c[3])), messages, answers, upper(c[6])));
        }
        if (cases.isEmpty()) throw new IllegalArgumentException("no cases");
        return cases;
    }

    private boolean check(String what, String got, String want) {
        if (got.equals(want)) return true;
        System.err.println("  FAIL " + what + " is " + got + ", want " + want);
        failures.incrementAndGet();
        return false;
    }

    private static boolean isStatus(String answer) {
        return Character.isUpperCase(answer.charAt(0));
    }

    /** {@code want} says in which form. */
    private static String describe(Case c, TenantActor.Turn turn, String want) {
        if (turn.status() != TenantVmStatus.OK) return turn.status().name();
        if (want.startsWith("hex:")) return "hex:" + HexFormat.of().formatHex(turn.reply());
        if (c.guest.types != null) {
            if (turn.reply().length == 0) return "empty";
            try {
                return c.guest.types.reply(c.kind, turn.reply());
            } catch (ValueRefusedException refused) {
                return refused.getMessage();
            }
        }
        if (turn.reply().length != 8) return turn.reply().length + " bytes";
        return Long.toString(ByteBuffer.wrap(turn.reply()).order(ByteOrder.LITTLE_ENDIAN).getLong());
    }

    private boolean runCase(Case c, int number, boolean async) {
        try (TenantVm vm = host.open(c.name + "." + number, c.guest.loaded, c.deadline); TenantActor actor = vm.spawn(c.kind)) {
            List<TenantActor.Turn> got;
            if (async) {
                List<CompletableFuture<TenantActor.Turn>> started = c.messages.stream().map(actor::callAsync).toList();
                got = started.stream().map(CompletableFuture::join).toList();
            } else {
                got = c.messages.stream().map(message -> actor.call(message, 4096)).toList();
            }
            boolean ok = true;
            for (int i = 0; i < got.size(); ++i)
                ok &= check(c.name + ": answer " + (i + 1), describe(c, got.get(i), c.answers.get(i)), c.answers.get(i));
            vm.beginShutdown();
            ok &= check(c.name + ": the end", vm.waitClosed().name(), c.end);
            TenantUsage usage = vm.usage();
            // An actor that no case asks about can have restarted too.
            boolean counted = usage.actorRestarts() >= c.answers.stream().filter("ACTOR_RESTARTED"::equals).count()
                    && usage.actorsTerminated() == (c.answers.contains("ACTOR_TERMINATED") ? 1 : 0) && usage.liveActors() == 0;
            return ok & check(c.name + ": the usage", counted ? "right" : usage.toString(), "right");
        }
    }

    private int run(Path folder, String casesPath) throws Exception {
        List<Case> cases = readCases(folder, casesPath);
        for (Case c : cases) System.out.printf("  %-28s %s%n", c.name, runCase(c, 0, false) ? "ok" : "FAILED");
        List<Thread> threads = new ArrayList<>();
        for (Case c : cases)
            for (int i = 0; i < TENANTS; ++i) {
                int number = i;
                threads.add(new Thread(() -> {
                    try {
                        runCase(c, number, false);
                        if (c.answers.stream().noneMatch(AttoSuite::isStatus)) runCase(c, number + TENANTS, true);
                    } catch (Throwable thrown) {
                        check(c.name, thrown.toString(), "an answer");
                    }
                }));
            }
        threads.forEach(Thread::start);
        for (Thread thread : threads) thread.join();
        for (Case c : cases) {
            if (c.guest.types != null) c.guest.types.close();
            c.guest.loaded.close();
        }
        System.out.println(failures.get() == 0 ? "ATTO_SUITE_PASS: " + cases.size() + " cases, then " + threads.size() + " tenants at once"
                : "ATTO_SUITE_FAIL: " + failures);
        return failures.get() == 0 ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        System.exit(runAll(args));
    }

    /** What {@code main} does, without the exit. */
    static int runAll(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("usage: LIBTENANTVM GUESTS_FOLDER CASES_TSV");
            return 2;
        }
        try (TenantVmHost host = new TenantVmHost(Path.of(args[0]).toAbsolutePath(), 8, 1000)) {
            return new AttoSuite(host).run(Path.of(args[1]), args[2]);
        }
    }
}
