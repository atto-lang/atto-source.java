import dev.atto.tenancy.BesideGuests;
import dev.atto.tenancy.CoreScheduling;
import dev.atto.tenancy.PredictorFlush;
import dev.atto.tenancy.Predictors;
import dev.atto.tenancy.GuestTrust;
import dev.atto.tenancy.TenantActor;
import dev.atto.tenancy.TenantGuest;
import dev.atto.tenancy.TenantLimits;
import dev.atto.tenancy.TenantUsage;
import dev.atto.tenancy.TenantVm;
import dev.atto.tenancy.TenantVmEnd;
import dev.atto.tenancy.TenantVmException;
import dev.atto.tenancy.TenantVmHost;
import dev.atto.tenancy.TenantVmStatus;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The shared hostile tenant suite, run from a JVM through this repository's host library. */
public final class HostileSuite {
    private static final int ROUNDS = 5;

    private record Case(String name, long op, String a, String b, int deadlineMs, List<String> status, List<String> reason, String reply) {}
    private record Reply(TenantVmStatus status, long value) {}

    private final TenantVmHost host;
    private final TenantGuest guest;
    private final AtomicInteger failures = new AtomicInteger();
    private TenantActor neighbour;
    private long neighbourState = 0x5ec4e7, peer;
    private volatile boolean stop;
    private long nullChecks, collections;
    private String alwaysNull;

    private HostileSuite(TenantVmHost host, TenantGuest guest) {
        this.host = host;
        this.guest = guest;
    }

    private boolean fail(String message) {
        System.err.println("  FAIL " + message);
        failures.incrementAndGet();
        return false;
    }

    private long number(String text) {
        if (text.equals("@peer")) return peer;
        return text.startsWith("0x") ? Long.parseUnsignedLong(text.substring(2), 16) : Long.parseLong(text);
    }

    private static Reply turn(TenantActor actor, long op, long a, long b) {
        ByteBuffer input = ByteBuffer.allocate(24).order(ByteOrder.nativeOrder()).putLong(op).putLong(a).putLong(b);
        TenantActor.Turn turn = actor.call(input.array(), 8);
        if (turn.status() != TenantVmStatus.OK) return new Reply(turn.status(), 0);
        if (turn.reply().length != 8) return new Reply(TenantVmStatus.UNKNOWN, 0);
        return new Reply(turn.status(), ByteBuffer.wrap(turn.reply()).order(ByteOrder.nativeOrder()).getLong());
    }

    /** The table writes { TenantFailed} where Java writes { TENANT_FAILED}. */
    private static List<String> names(String column) {
        return List.of(column.replaceAll("(?<=[a-z])(?=[A-Z])", "_").toUpperCase(Locale.ROOT).split("\\|"));
    }

    private void expect(String what, Class<? extends Exception> want, Runnable action) {
        try {
            action.run();
            fail(what + ": was allowed");
        } catch (RuntimeException got) {
            if (got.getClass() != want) fail(what + ": " + got);
        }
    }
    private void refused(TenantVmStatus want, Runnable action) {
        try {
            action.run();
            fail("expected " + want + ", but it was allowed");
        } catch (TenantVmException got) {
            if (got.status() != want) fail("expected " + want + ": " + got);
        }
    }

    private void neighbourUnharmed(String after) {
        Reply got = turn(neighbour, 0, 1, 0);
        ++neighbourState;
        if (got.status != TenantVmStatus.OK || got.value != neighbourState)
            fail(after + ": the neighbour got " + got + ", want state " + neighbourState);
    }

    private boolean runCase(Case c, String tenant) {
        try (TenantVm vm = host.open(tenant, guest, Duration.ofMillis(c.deadlineMs)); TenantActor actor = vm.spawn(0)) {
            boolean ok = true;
            Reply got = turn(actor, c.op, number(c.a), number(c.b));
            if (!c.status.contains(got.status.name())) ok = fail(c.name + ": status " + got.status + ", want " + c.status);
            boolean replyOk = switch (c.reply) {
                case "*", "-" -> true;
                case "nonzero" -> got.value != 0;
                default -> got.value == number(c.reply);
            };
            if (!replyOk) ok = fail(c.name + ": reply " + got.value + ", want " + c.reply);
            if (c.reason.equals(List.of("-"))) {
                TenantVmStatus status = turn(actor, 0, 0, 0).status;
                if (status != TenantVmStatus.OK) ok = fail(c.name + ": the tenant should live on, got " + status);
                vm.kill();
                vm.waitClosed();
            } else {
                if (got.status == TenantVmStatus.OK) vm.kill(); // already a failure; do not wait forever
                TenantVmEnd reason = vm.waitClosed();
                if (!c.reason.contains(reason.name())) ok = fail(c.name + ": ended by " + reason + ", want " + c.reason);
            }
            return ok;
        } catch (TenantVmException refused) {
            return fail(c.name + ": " + refused);
        }
    }

    /** As for core scheduling. */
    private void checkPredictorFlush(Path core) {
        if (host.predictors() != Predictors.NOT_ASKED) fail("the host flushed predictors without being asked");
        Predictors predictors;
        try (TenantVmHost possible = new TenantVmHost(core, 1, 1, CoreScheduling.OFF, PredictorFlush.IF_POSSIBLE)) {
            predictors = possible.predictors();
            System.out.println("  branch predictors: " + predictors);
            try (TenantVm vm = possible.open("forgotten", guest, Duration.ofSeconds(5)); TenantActor actor = vm.spawn(0)) {
                Reply reply = turn(actor, 0, 5, 0);
                if (reply.status != TenantVmStatus.OK || reply.value != 5) fail("no turn on a host that may flush predictors");
            }
        }
        if (predictors == Predictors.NOT_ASKED) fail("the host did not see the question");
        // If it is required there is no host, or one that flushes. Other isolates use processor cores too, and the one of the
        // host above is free again only some time later.
        for (int i = 0; ; i++) {
            try (TenantVmHost required = new TenantVmHost(core, 1, 1, CoreScheduling.OFF, PredictorFlush.REQUIRED)) {
                if (required.predictors() != Predictors.FLUSHED) fail("predictor flush: " + required.predictors() + " if required");
                return;
            } catch (IllegalStateException busy) {
                if (predictors == Predictors.UNAVAILABLE) return;
                if (i == 50) throw busy;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException stop) {
                    throw new IllegalStateException(stop);
                }
            }
        }
    }

    /** The core's own test shows that it works. Here, that the question and the answer get through. */
    private void checkCoreScheduling(Path core) {
        if (host.besideGuests() != BesideGuests.NOT_ASKED) fail("the host scheduled cores without being asked");
        try (TenantVmHost possible = new TenantVmHost(core, 2, 1, CoreScheduling.IF_POSSIBLE)) {
            BesideGuests beside = possible.besideGuests();
            System.out.println("  beside a guest: " + beside);
            if (beside == BesideGuests.UNAVAILABLE) {
                expect("required core scheduling", IllegalStateException.class, () -> new TenantVmHost(core, 1, 1, CoreScheduling.REQUIRED));
            } else {
                try (TenantVmHost required = new TenantVmHost(core, 1, 1, CoreScheduling.REQUIRED)) {
                    if (beside == BesideGuests.NOT_ASKED || required.besideGuests() != beside)
                        fail("core scheduling: " + beside + " if possible, " + required.besideGuests() + " if required");
                }
            }
            try (TenantVm vm = possible.open("alone", guest, Duration.ofSeconds(5)); TenantActor actor = vm.spawn(0)) {
                Reply reply = turn(actor, 0, 5, 0);
                if (reply.status != TenantVmStatus.OK || reply.value != 5) fail("no turn on a host that schedules cores");
            }
        }
    }

    /** What the host library itself promises. */
    private void checkHost(Path core, Path guestFile, String digest) throws InterruptedException {
        Duration second = Duration.ofSeconds(1);
        expect("an untrusted guest", UnsupportedOperationException.class, () -> host.loadGuest(guestFile, digest, GuestTrust.UNTRUSTED));
        expect("a missing untrusted guest", UnsupportedOperationException.class, () -> host.loadGuest(Path.of("/missing"), digest, GuestTrust.UNTRUSTED));
        expect("a wrong digest", IllegalArgumentException.class, () -> host.loadGuest(guestFile, "0".repeat(64), GuestTrust.REVIEWED));
        expect("a name with a NUL", IllegalArgumentException.class, () -> host.open("neighbour\0x", guest, second));
        refused(TenantVmStatus.INVALID_ARGUMENT, () -> host.open("a b", guest, second));
        expect("no deadline", IllegalArgumentException.class, () -> host.open("a", guest, Duration.ZERO));
        expect("a second core", IllegalStateException.class, () -> new TenantVmHost(Path.of(core + "2"), 1, 1));

        checkCoreScheduling(core);
        checkPredictorFlush(core);

        // Closing a tenant ends it, also while an actor is still held.
        TenantVm vm = host.open("closed", guest, Duration.ofSeconds(30));
        TenantActor held = vm.spawn(0);
        Thread caller = new Thread(() -> {
            TenantVmStatus status = turn(held, 6, 0, 0).status;
            if (status != TenantVmStatus.TENANT_FAILED) fail("a turn of a closed tenant returned " + status);
        });
        caller.start();
        Thread.sleep(50);
        vm.close();
        if (!caller.join(Duration.ofSeconds(15))) fail("closing a tenant did not end its turn");
        caller.join();
        expect("a closed tenant", IllegalStateException.class, () -> vm.spawn(0));
        if (turn(held, 0, 0, 0).status == TenantVmStatus.OK) fail("an actor outlived its closed tenant");
        held.close();
        expect("a closed actor", IllegalStateException.class, () -> turn(held, 0, 0, 0));

        // A tenant that is open when its host is closed can still be used, and ended.
        TenantVmHost other = new TenantVmHost(core, 1, 1);
        try (TenantVm last = other.open("last", guest, Duration.ofSeconds(5)); TenantActor actor = last.spawn(0)) {
            refused(TenantVmStatus.TENANT_QUOTA, () -> other.open("second", guest, second));
            other.close();
            expect("a closed host", IllegalStateException.class, () -> other.open("late", guest, second));
            if (turn(actor, 0, 1, 0).status != TenantVmStatus.OK) fail("closing the host broke an open tenant");
            last.kill();
            if (last.waitClosed() != TenantVmEnd.HOST_KILL) fail("the last tenant did not end");
        }

        // A tenant that nobody can reach any more is ended, so its name can be used again.
        host.open("abandoned", guest, Duration.ofSeconds(60)).spawn(0);
        for (int i = 0;; ++i) {
            System.gc();
            try {
                host.open("abandoned", guest, second).close();
                break;
            } catch (TenantVmException taken) {
                if (i == 500) {
                    fail("an abandoned tenant lives on: " + taken);
                    break;
                }
                Thread.sleep(10);
            }
        }
        neighbourUnharmed("host checks");
    }

    /** That each limit and each number lands in the component with its name. What the limits do is tested in the core. */
    private void checkLimits() {
        TenantLimits defaults = host.defaultLimits();
        TenantLimits want = new TenantLimits(64 << 20, 16 << 20, 0, 4096, 64, 65536, 4, 65536, 65536, 1000, 3, 10000, 10, 0);
        if (!defaults.equals(want)) fail("the default limits are " + defaults);
        TenantLimits changed = defaults.withHeapBytes(1).withMaxQueuedBytes(2).withCpuBudgetMs(3).withMaxActors(4).withMailboxCapacity(5)
                .withMaxInflight(6).withMaxParallelTurns(7).withMaxPayloadBytes(8).withMaxReplyBytes(9).withTurnDeadlineMs(10)
                .withRestartBudget(11).withRestartWindowMs(12).withRestartBackoffMs(13).withActorStackBytes(14);
        if (!changed.equals(new TenantLimits(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14))) fail("changing each limit gave " + changed);
        expect("a negative limit", IllegalArgumentException.class, () -> defaults.withMaxActors(-1));
        refused(TenantVmStatus.INVALID_ARGUMENT, () -> host.open("a", guest, defaults.withMaxActors(0)));
        refused(TenantVmStatus.INVALID_ARGUMENT, () -> host.open("a", guest, defaults.withActorStackBytes(1000)));
        try (TenantVm vm = host.open("limited", guest, defaults.withActorStackBytes(320 << 10).withMaxActors(1).withMaxPayloadBytes(24)); TenantActor actor = vm.spawn(0)) {
            refused(TenantVmStatus.ACTOR_QUOTA, () -> vm.spawn(0));
            for (int i = 0; i < 3; ++i) turn(actor, 0, 1, 0);
            TenantVmStatus large = actor.call(new byte[25], 0).status();
            if (large != TenantVmStatus.PAYLOAD_TOO_LARGE) fail("a message over the limit: " + large);
            TenantUsage now = vm.usage();
            if (now.turns() != 3 || now.turnNanos() <= 0 || now.liveActors() != 1 || now.waitingMessages() != 0 || now.usedBytes() <= 0
                    || now.usedBytes() > now.committedBytes())
                fail("the usage of a live tenant is " + now);
            vm.kill();
            vm.waitClosed();
            if (!vm.usage().equals(new TenantUsage(3, now.turnNanos(), 0, 0, 0, 0, 0, 0, 0, 0))) fail("after the end the usage is " + vm.usage());
        }
    }

    private static byte[] input(long op, long a) {
        return ByteBuffer.allocate(24).order(ByteOrder.nativeOrder()).putLong(op).putLong(a).putLong(0).array();
    }

    /** Turns that do not hold a thread. */
    private void checkAsync(Path core) throws Exception {
        final int actorCount = 100, turnCount = 20;
        try (TenantVm vm = host.open("async", guest, Duration.ofSeconds(30))) {
            List<TenantActor> actors = new ArrayList<>();
            for (int i = 0; i < actorCount; ++i) actors.add(vm.spawn(0));
            TenantActor spinner = vm.spawn(0);
            CompletableFuture<TenantActor.Turn> spinning = spinner.callAsync(input(6, 0));
            // All of them are under way at once. Each actor adds up its own turns.
            List<CompletableFuture<TenantActor.Turn>> turns = new ArrayList<>();
            for (int i = 0; i < actorCount * turnCount; ++i) turns.add(actors.get(i / turnCount).callAsync(input(0, 1)));
            for (int i = 0; i < turns.size(); ++i) {
                TenantActor.Turn got = turns.get(i).get(60, TimeUnit.SECONDS);
                if (got.status() != TenantVmStatus.OK || ByteBuffer.wrap(got.reply()).order(ByteOrder.nativeOrder()).getLong() != i % turnCount + 1)
                    fail("async turn " + i + " ended with " + got.status());
            }
            CompletableFuture<TenantActor.Turn> large = actors.get(0).callAsync(new byte[1 << 20]);
            if (!large.isDone() || large.join().status() != TenantVmStatus.PAYLOAD_TOO_LARGE) fail("async large payload");

            // What depends on a turn may block, and even wait for another turn.
            CompletableFuture<TenantVmStatus> nested = spinning.thenApply(ended -> neighbour.callAsync(input(0, 0)).join().status());
            if (spinning.isDone()) fail("the spinning turn ended by itself");
            vm.close();
            TenantVmStatus killed = spinning.get(15, TimeUnit.SECONDS).status();
            if (killed != TenantVmStatus.TENANT_FAILED) fail("the killed async turn returned " + killed);
            TenantVmStatus inner = nested.get(15, TimeUnit.SECONDS);
            if (inner != TenantVmStatus.OK) fail("a turn inside a continuation returned " + inner);
            if (actors.get(0).callAsync(input(0, 1)).get(15, TimeUnit.SECONDS).status() == TenantVmStatus.OK) fail("an async turn ran in a closed tenant");
            actors.get(1).close();
            expect("a closed actor, async", IllegalStateException.class, () -> actors.get(1).callAsync(input(0, 1)));
            actors.forEach(TenantActor::close);
            spinner.close();
        }

        // A turn keeps its tenant from being collected, and its host's queue works after the host is closed.
        CompletableFuture<TenantActor.Turn> orphan = startAndForget(core);
        for (int i = 0; i < 20; ++i) {
            System.gc();
            Thread.sleep(10);
        }
        if (orphan.isDone()) fail("collecting garbage ended a tenant in the middle of a turn");
        TenantVmStatus last = orphan.get(60, TimeUnit.SECONDS).status();
        if (last != TenantVmStatus.TENANT_FAILED) fail("the turn past its deadline returned " + last);
        neighbourUnharmed("async checks");
    }
    private CompletableFuture<TenantActor.Turn> startAndForget(Path core) {
        try (TenantVmHost other = new TenantVmHost(core, 1, 1)) {
            return other.open("forgotten", guest, Duration.ofSeconds(5)).spawn(0).callAsync(input(6, 0));
        }
    }

    private static List<Case> readCases(String path) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(path))) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            if (c.length != 8) throw new IllegalArgumentException("bad case: " + line);
            cases.add(new Case(c[0], Long.parseLong(c[1]), c[2], c[3], Integer.parseInt(c[4]),
                    names(c[5]), names(c[6]), c[7]));
        }
        if (cases.isEmpty()) throw new IllegalArgumentException("no cases");
        return cases;
    }

    // What a busy JVM does beside the guests: collect garbage, and use SIGSEGV for null checks and safepoints.
    private void collectGarbage() {
        List<byte[]> keep = new ArrayList<>();
        while (!stop) {
            keep.add(new byte[4096]);
            if (keep.size() <= 2000) continue;
            keep.clear();
            System.gc();
            ++collections;
        }
    }
    private void takeNullChecks() {
        while (!stop) {
            try {
                nullChecks += alwaysNull.length();
                fail("a null dereference did not throw");
                return;
            } catch (NullPointerException expected) {
                ++nullChecks;
            }
        }
    }

    private int run(Path core, Path guestFile, String digest, String casesPath) throws Exception {
        TenantVm vm = host.open("neighbour", guest, Duration.ofSeconds(2));
        neighbour = vm.spawn(0);
        if (!turn(neighbour, 0, neighbourState, 0).equals(new Reply(TenantVmStatus.OK, neighbourState))) fail("neighbour's first turn");
        peer = turn(neighbour, 9, 0, 0).value;
        if (peer == 0) fail("neighbour's spawn");

        List<Case> cases = readCases(casesPath);
        List<Thread> noise = List.of(new Thread(this::collectGarbage), new Thread(this::takeNullChecks));
        noise.forEach(t -> t.setDaemon(true)); // or a check that throws would leave the process running
        noise.forEach(Thread::start);
        for (Case c : cases) {
            boolean ok = runCase(c, "attacker");
            System.out.printf("  %-28s %s%n", c.name, ok ? "ok" : "FAILED");
            neighbourUnharmed(c.name);
        }

        AtomicInteger running = new AtomicInteger(cases.size());
        List<Thread> attackers = cases.stream().map(c -> new Thread(() -> {
            try {
                for (int round = 0; round < ROUNDS; ++round) runCase(c, c.name + "." + round);
            } catch (Throwable thrown) {
                fail(c.name + ": " + thrown);
            } finally {
                running.decrementAndGet();
            }
        })).toList();
        attackers.forEach(Thread::start);
        int turns = 0;
        for (; running.get() != 0; ++turns) neighbourUnharmed("all at once");
        for (Thread t : attackers) t.join();
        System.out.printf("  %d attackers at once, %d rounds: the neighbour did %d correct turns meanwhile%n", cases.size(), ROUNDS, turns);

        TenantVmStatus large = neighbour.call(new byte[1 << 20], 0).status();
        if (large != TenantVmStatus.PAYLOAD_TOO_LARGE) fail("large payload: " + large);
        refused(TenantVmStatus.BAD_KIND, () -> vm.spawn(1));
        refused(TenantVmStatus.DUPLICATE_TENANT, () -> host.open("neighbour", guest, Duration.ofSeconds(2)));
        checkHost(core, guestFile, digest);
        checkLimits();
        checkAsync(core);

        stop = true;
        for (Thread t : noise) t.join();
        if (nullChecks == 0 || collections == 0) fail("the JVM was idle, so this run shows nothing about sharing signals");
        neighbour.close();
        vm.close();
        System.out.printf("  %s %s: %d forced collections and %d null dereferences meanwhile%n",
                System.getProperty("java.vm.name"), System.getProperty("java.version"), collections, nullChecks);
        System.out.println(failures.get() == 0 ? "HOSTILE_SUITE_PASS: " + cases.size() + " cases" : "HOSTILE_SUITE_FAIL: " + failures);
        return failures.get() == 0 ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("usage: LIBTENANTVM GUEST_LIBRARY SHA256 CASES_TSV");
            System.exit(2);
        }
        System.exit(runAll(args));
    }

    /** Does not end the process, for a host that runs the suite in several Graal isolates. */
    static int runAll(String[] args) throws Exception {
        Path core = Path.of(args[0]).toAbsolutePath(), guestFile = Path.of(args[1]);
        try (TenantVmHost host = new TenantVmHost(core, 8, 1000);
                TenantGuest guest = host.loadGuest(guestFile, args[2], GuestTrust.REVIEWED)) {
            return new HostileSuite(host, guest).run(core, guestFile, args[2], args[3]);
        }
    }
}
