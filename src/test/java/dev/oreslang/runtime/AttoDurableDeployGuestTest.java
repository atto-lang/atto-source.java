package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoDurableKeyedActorsV1.KeyState;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Status;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Node;
import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoDeployTargetV1;
import dev.oreslang.runtime.deploy.AttoDeployTestKey;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Saved actors under load, and an operator who changes their code through the
 * control socket: with the real atto-deploy if ATTO_DEPLOY names it, else with
 * the same requests.
 */
@Timeout(300)
@DisabledOnOs(OS.WINDOWS)
final class AttoDurableDeployGuestTest {
    private static final int SHARDS = 16, KEYS = 48;

    private final AttoDurableKeyedActorsGuestTest base = new AttoDurableKeyedActorsGuestTest();
    /** Only the thread that made a context may close it. */
    private final ExecutorService linker = Executors.newSingleThreadExecutor(task -> new Thread(task, "linker"));
    private final Map<String, List<Context>> contexts = new ConcurrentHashMap<>();
    private final Set<String> closed = ConcurrentHashMap.newKeySet();
    private final AtomicInteger loads = new AtomicInteger();
    /** What the endpoint told the host's log. */
    private final List<String> reports = Collections.synchronizedList(new ArrayList<>());
    private final List<CompletableFuture<?>> loading = Collections.synchronizedList(new ArrayList<>());
    private AttoDurableKeyedActorsGuestTest.Host h;
    private AttoDurableDeployTargetV1 target;
    private AttoDeployEndpointV1 endpoint;
    private Thread control;
    private volatile boolean stop;
    private volatile Throwable controlFailure;
    private Path socket, trust;

    @BeforeEach void start() throws Exception {
        // Short, because a socket path may have about 100 bytes, and private to this user.
        base.folder = Files.createTempDirectory(Path.of("/tmp"), "atto-dur-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = base.folder.resolve("ctl");
        process(null, null, () -> { });
    }

    private interface Before { void run() throws Exception; }

    /**
     * Another process with v1 built in, on the same saved actors.
     *
     * @param build  it has a store and is this build, or null
     * @param newer  as for the table
     * @param before runs between making the table and offering it
     */
    private void process(String build, String newer, Before before) throws Exception {
        stop = false;
        h = base.new Host(AttoDurableKeyedActorsGuestTest.version("v1"), SHARDS, newer);
        target = new AttoDurableDeployTargetV1(h.table, h.nodes, this::load, node -> {
            List<Context> own = contexts.remove(node.name());
            if (own != null) CompletableFuture.runAsync(() -> own.forEach(context -> context.close(true)), linker).join();
            assertTrue(closed.add(node.name()), "closed twice");
        });
        endpoint = AttoDeployEndpointV1.open(socket);
        if (trust != null) endpoint.trust(trust);
        if (build != null) endpoint.keepPromoted(Files.createDirectories(base.folder.resolve("store"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))), build, 60_000, reports::add);
        before.run();
        assertTrue(endpoint.add("counters", "Counter", target));
        assertFalse(endpoint.add("counters", "Counter", target));
        control = new Thread(() -> {
            try {
                while (!stop) endpoint.poll(100);
            } catch (Throwable failure) {
                controlFailure = failure;
            }
        }, "control");
        control.start();
    }

    private void endProcess() throws Exception {
        stop = true;
        control.join();
        for (var load : loading) load.handle((nodes, failure) -> null).join();
        endpoint.close();
        assertFalse(Files.exists(socket));
        base.closeAll();
        base.open.clear();
        CompletableFuture.runAsync(() -> contexts.values().forEach(all -> all.forEach(context -> context.close(true))), linker).join();
        contexts.clear();
        closed.clear();
    }

    @AfterEach void end() throws Exception {
        endProcess();
        linker.shutdown();
        try (var files = Files.walk(base.folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
        assertNull(controlFailure);
    }

    private CompletableFuture<List<Node>> load(Path path, String sha256) {
        int number = loads.getAndIncrement();
        CompletableFuture<List<Node>> load = CompletableFuture.supplyAsync(() -> {
            try {
                byte[] bytes = Files.readAllBytes(path);
                if (!sha(bytes).equals(sha256)) throw new IOException("the file does not have this SHA-256");
                List<Node> nodes = new ArrayList<>();
                for (String name : List.of("new" + number + "a", "new" + number + "b")) {
                    List<Context> own = new ArrayList<>();
                    nodes.add(AttoDurableKeyedActorsGuestTest.link(own, name, new String(bytes, StandardCharsets.UTF_8)));
                    contexts.put(name, own);
                }
                return nodes;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, linker);
        loading.add(load);
        return load;
    }

    private static String sha(byte[] bytes) {
        return HexFormat.of().formatHex(assertDoesNotThrow(() -> MessageDigest.getInstance("SHA-256")).digest(bytes));
    }

    /** The version as a file, and its SHA-256. */
    private String[] image(String name) throws Exception {
        String source = AttoDurableKeyedActorsGuestTest.version(name.equals("crash") ? "v2" : name);
        if (name.equals("crash")) {
            String good = source;
            source = source.replace("s.count = s.count + 1;", "s.count = Integer.div_trunc(s.count, s.count - s.count);");
            assertNotEquals(good, source);
        }
        Path file = base.folder.resolve(name + ".atto");
        Files.writeString(file, source);
        return new String[]{file.toString(), sha(Files.readAllBytes(file))};
    }

    private void until(String what, BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!ready.getAsBoolean()) {
            assertNull(controlFailure);
            assertTrue(System.nanoTime() < deadline, () -> what + ": " + ask("inspect") + target.problem());
            Thread.sleep(5);
        }
    }

    /** Until each key has answered this many messages. Slow storage may take long
     *  for the backlog, so this fails only if the slowest key stands still. */
    private void answered(List<String> keys, int messages) throws Exception {
        for (int least; (least = slowest(keys)) < messages; ) {
            int before = least;
            until("messages run", () -> slowest(keys) > before);
        }
    }

    private int slowest(List<String> keys) { return keys.stream().mapToInt(key -> h.out(key).size()).min().orElseThrow(); }

    /** One raw request; an empty reply if the connection was closed without one. */
    private String raw(byte[] request) {
        try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(socket));
            for (ByteBuffer rest = ByteBuffer.wrap(request); rest.hasRemaining(); ) client.write(rest);
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            Channels.newInputStream(client).transferTo(reply);
            return reply.toString(StandardCharsets.UTF_8);
        } catch (IOException gone) {
            return "";
        }
    }

    private String ask(String... fields) {
        String reply = raw(("atto-deploy-control/1\t" + String.join("\t", fields) + "\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(reply.endsWith("end\n"), reply);
        return reply;
    }

    private static String field(String reply, String key) {
        return reply.lines().filter(line -> line.startsWith(key + "\t")).reduce((first, last) -> last).map(line -> line.substring(key.length() + 1)).orElse("");
    }

    private static int status(String reply) { return Integer.parseInt(reply.split("\t")[1]); }

    private String[] issue() { return field(ask("issue", "counters"), "operation").split(":"); }

    /** One command of atto-deploy. It must exit with {@code code}. */
    private String operate(int code, String verb, String... options) throws Exception {
        int actual;
        String text;
        String command = System.getenv("ATTO_DEPLOY");
        if (command != null && !command.isEmpty()) {
            List<String> line = new ArrayList<>(List.of(command, verb, "--socket", socket.toString(), "--cohort", "counters"));
            line.addAll(List.of(options));
            Process run = new ProcessBuilder(line).redirectErrorStream(true).start();
            text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            actual = run.waitFor();
        } else {
            Map<String, String> option = IntStream.range(0, options.length / 2).boxed().collect(Collectors.toMap(i -> options[2 * i], i -> options[2 * i + 1]));
            String epoch = field(ask("inspect"), "epoch");
            String changes = option.get("--lose-changes");
            List<String> request = new ArrayList<>(List.of(switch (verb) {
                case "rollback" -> changes == null ? "traffic" : "restore";
                case "canary" -> "canary-start";
                default -> verb;
            }, "counters"));
            request.addAll(List.of(issue()));
            request.add(epoch);
            switch (verb) {
                case "stage" -> request.addAll(List.of(option.get("--sha256"), option.get("--image")));
                case "traffic" -> request.add(option.get("--percent") + "00");
                case "rollback" -> request.add(changes == null ? "0" : changes);
                case "canary" -> request.addAll(List.of(Arrays.stream(option.get("--steps").split(",")).map(step -> step + "00").collect(Collectors.joining(",")),
                        option.get("--samples") + "," + option.get("--step-timeout") + "000,0"));
                default -> { }
            }
            text = ask(request.toArray(String[]::new));
            actual = status(text) == 0 ? 0 : 1;
            if (verb.equals("canary") && actual == 0) {
                while (Set.of("running", "rolling-back").contains(text = field(ask("inspect"), "canary"))) Thread.sleep(20);
                actual = text.equals("promoted") ? 0 : 1;
            }
        }
        assertEquals(code, actual, verb + " " + String.join(" ", options) + "\n" + text);
        return text;
    }

    private String stage(int code, String name) throws Exception {
        String[] image = image(name);
        return operate(code, "stage", "--image", image[0], "--sha256", image[1]);
    }

    private long onNew() {
        return IntStream.range(0, SHARDS).filter(s -> h.table.placement(s).owner().startsWith("new")).count();
    }

    @Test void anOperatorChangesTheCodeOfActorsUnderLoad() throws Exception {
        List<String> keys = IntStream.range(0, KEYS).mapToObj(i -> "key-" + i).toList();
        AtomicInteger sent = new AtomicInteger();
        var sending = new Object() { volatile boolean stop; volatile Throwable failure; };
        Thread sender = new Thread(() -> {
            try {
                for (int n = 1; !sending.stop; n++) {
                    for (String key : keys) h.table.tell(key, "m" + n, 1L);
                    sent.set(n);
                    while (!sending.stop && h.outputs.values().stream().mapToLong(List::size).sum() < (n - 5L) * KEYS) Thread.sleep(1);
                }
            } catch (Throwable failure) {
                sending.failure = failure;
            }
        }, "sender");
        sender.start();
        try {
            // Message n of a key adds 1, so its answer is n * 1010 and one digit that
            // tells the version: 7 is the old one, 1 the new one, 5 back from the new one.
            assertEquals("7", digits(keys, sent));

            assertTrue(stage(1, "v3-one-way").contains("INCOMPATIBLE"), "a version without a way back");
            String[] v2 = image("v2");
            assertTrue(operate(1, "stage", "--image", v2[0], "--sha256", image("crash")[1]).contains("INVALID_ARTIFACT"), "another file than promised");

            stage(0, "v2");
            operate(0, "traffic", "--percent", "25");
            until("a quarter of the shards", () -> onNew() == 4);
            assertEquals("17", digits(keys, sent));
            operate(0, "rollback");
            operate(0, "abort");
            until("the image is unloaded", () -> field(ask("inspect"), "images").equals("0"));
            assertEquals("57", digits(keys, sent));

            stage(0, "crash");
            operate(1, "canary", "--steps", "10,100", "--samples", "20", "--step-timeout", "60");
            until("the image is unloaded", () -> field(ask("inspect"), "images").equals("0"));
            assertEquals("57", digits(keys, sent), "no message was lost to the bad version");

            stage(0, "v2");
            operate(0, "canary", "--steps", "10,50,100", "--samples", "100", "--step-timeout", "60");
            assertEquals("1", digits(keys, sent));
            until("the old nodes leave", () -> h.table.nodes().size() == 2 && closed.containsAll(Set.of("a", "b")));
            String end = ask("inspect");
            assertEquals(v2[1], field(end, "stable"));
            assertEquals("promoted", field(end, "canary"));
            assertEquals("1", field(end, "images"));
            assertNull(target.problem());
        } finally {
            sending.stop = true;
            sender.join();
        }
        assertNull(sending.failure);
        answered(keys, sent.get());
        digits(keys, null);
        for (String key : keys) assertNotEquals(KeyState.STOPPED, h.status(key).state());
        System.out.println("PASS atto-deploy of saved actors, " + (sent.get() * KEYS) + " messages, "
                + (System.getenv("ATTO_DEPLOY") == null ? "protocol only" : "real command"));
    }

    /** Waits until each key has run a message that was sent after this call. Returns the versions' digits of the last answers. */
    private String digits(List<String> keys, AtomicInteger sent) throws Exception {
        int from = sent == null ? 0 : sent.get() + 1;
        answered(keys, from + 1);
        Set<Character> digits = new TreeSet<>();
        for (String key : keys) {
            List<String> out = h.out(key);
            for (int n = 1; n <= out.size(); n++) {
                String answer = out.get(n - 1), start = "m" + n + "/0=" + n * 101;
                assertTrue(answer.startsWith(start) && answer.length() == start.length() + 1, key + ", message " + n + ": " + answer);
            }
            digits.add(out.getLast().charAt(out.getLast().length() - 1));
        }
        return digits.stream().map(String::valueOf).collect(Collectors.joining());
    }

    @Test void aRequestRunsOnceAndAStaleOneNever() throws Exception {
        String[] v2 = image("v2"), id = issue();
        String[] stage = {"stage", "counters", id[0], id[1], "1", v2[1], v2[0]};
        String first = ask(stage);
        assertEquals(0, status(first), first);
        assertEquals("0", field(first, "replayed"));
        String again = ask(stage);
        assertEquals("1", field(again, "replayed"));
        assertEquals(1, loads.get(), "a resent stage loads nothing");
        assertEquals("1", field(ask("receipt", "counters", id[0], id[1]), "replayed"));
        assertEquals(11, status(ask("promote", "counters", id[0], id[1], "1")), "the same ID for something else");
        assertEquals(13, status(ask("receipt", "counters", "12345", "1")), "another process's ID");
        assertEquals(7, status(ask("receipt", "counters", id[0], "99")), "never issued");

        id = issue();
        assertEquals(0, status(ask("traffic", "counters", id[0], id[1], "1", "10000")));
        id = issue();
        assertEquals(3, status(ask("traffic", "counters", id[0], id[1], "1", "0")));
        String[] older = issue(), newer = issue();
        assertEquals(0, status(ask("traffic", "counters", newer[0], newer[1], "2", "10000")));
        assertEquals(12, status(ask("traffic", "counters", older[0], older[1], "3", "0")), "overtaken: it may never run");
        assertEquals("10000", field(ask("inspect"), "candidate_bps"));

        id = issue();
        String late = ask("stage", "counters", id[0], id[1], "1", v2[1], v2[0]);
        assertEquals(3, status(late));
        assertEquals("0", field(late, "ran"));
        assertEquals(1, loads.get());

        operate(0, "promote");
        until("the old nodes leave", () -> h.table.nodes().size() == 2);
        // A refused second version is closed again, and the first one stays.
        assertTrue(stage(1, "v3-one-way").contains("INCOMPATIBLE"));
        until("only the promoted one is loaded", () -> field(ask("inspect"), "images").equals("1"));
        assertEquals(Set.of("a", "b", "new1a", "new1b"), closed);
    }

    @Test void aHeldCanaryWaitsForEachRelease() throws Exception {
        stage(0, "v2");
        String[] id = issue();
        assertEquals(0, status(ask("canary-start", "counters", id[0], id[1], "1", "5000,10000", "1,60000,0,held")));
        assertEquals("running", field(ask("inspect"), "canary"));
        assertEquals("0", field(ask("inspect"), "canary_waiting"));
        id = issue();
        assertEquals(4, status(ask("canary-continue", "counters", id[0], id[1], "2")), "nothing to release yet");
        id = issue();
        assertEquals(4, status(ask("promote", "counters", id[0], id[1], "2")), "a canary runs");
        for (int step = 1; step <= 2; step++) {
            for (int i = 0; i < KEYS; i++) assertEquals(Status.OK, h.tell("key-" + i, "m" + step, 1L));
            until("the step passes", () -> field(ask("inspect"), "canary_waiting").equals("1"));
            assertEquals(step + "/2", field(ask("inspect"), "canary_step"));
            id = issue();
            assertEquals(3, status(ask("canary-continue", "counters", id[0], id[1], "1")));
            id = issue();
            assertEquals(0, status(ask("canary-continue", "counters", id[0], id[1], String.valueOf(1 + step))));
            String next = step == 1 ? "running 2/2" : "promoted 2/2";
            until(next, () -> (field(ask("inspect"), "canary") + " " + field(ask("inspect"), "canary_step")).equals(next));
        }
        id = issue();
        assertEquals(5, status(ask("canary-cancel", "counters", id[0], id[1])), "it is over");
    }

    @Test void aCanaryCanBeStoppedWhileAMessageHangs() throws Exception {
        stage(0, "v2");
        h.store.holdCommit = new java.util.concurrent.CountDownLatch(1);
        h.tell("k", "m1", 1L);
        assertTrue(h.store.atCommit.await(60, TimeUnit.SECONDS));
        String[] id = issue();
        assertEquals(0, status(ask("canary-start", "counters", id[0], id[1], "1", "10000", "1,60000,0")));
        id = issue();
        assertEquals(0, status(ask("canary-cancel", "counters", id[0], id[1])));
        assertEquals("rolling-back", field(ask("inspect"), "canary"));
        id = issue();
        assertEquals(4, status(ask("abort", "counters", id[0], id[1], field(ask("inspect"), "epoch"))));
        h.store.holdCommit.countDown();
        until("rolled back", () -> field(ask("inspect"), "canary").equals("rolled-back"));
        until("unloaded", () -> field(ask("inspect"), "images").equals("0"));
        assertEquals(0, onNew());
        h.awaitOut("k", "m1/0=1017");
        assertNotEquals(KeyState.STOPPED, h.status("k").state());
    }

    @Test void oldCodeStaysUntilItsActorsAreConverted() throws Exception {
        List<String> keys = IntStream.range(0, 30).mapToObj(i -> "k" + i).toList();
        for (String key : keys) h.tell(key, "m1", 1L);
        until("all ran", () -> h.outputs.size() == 30);
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        for (String key : keys) h.tell(key, "m2", 1L);
        until("saved by the new version", () -> keys.stream().allMatch(key -> h.out(key).size() == 2));
        operate(0, "rollback");
        operate(0, "abort");
        until("unloaded", () -> field(ask("inspect"), "images").equals("0"));
        // No actor got a message meanwhile, and yet the old version alone can read them all.
        var states = h.table.check(h.nodes.getFirst().executor()).states();
        assertEquals(List.of(30L), states.stream().map(AttoDurableKeyedActorsV1.SavedVersion::actors).toList());
        assertNull(states.getFirst().problem());
        for (String key : keys) h.tell(key, "m3", 1L);
        until("they go on", () -> keys.stream().allMatch(key -> h.out(key).size() == 3));
        for (String key : keys) assertEquals("m3/0=3035", h.out(key).getLast());
    }

    /** Message n to every key, and the digit that tells which version ran it. */
    private void ran(List<String> keys, int n, int digit) throws Exception {
        for (String key : keys) h.tell(key, "m" + n, 1L);
        until("message " + n, () -> keys.stream().allMatch(key -> !h.out(key).isEmpty() && h.out(key).getLast().startsWith("m" + n + "/")));
        for (String key : keys) assertEquals("m" + n + "/0=" + n * 101 + digit, h.out(key).getLast());
    }

    @Test void aRestartedProcessContinuesOnThePromotedVersion() throws Exception {
        List<String> keys = IntStream.range(0, 30).mapToObj(i -> "k" + i).toList();
        String[] v2 = image("v2");
        endProcess();
        process("build-1", null, () -> { });
        ran(keys, 1, 7);
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        endProcess();

        // It had all traffic, but nobody promoted it.
        process("build-1", null, () -> { });
        assertEquals("host", field(ask("inspect"), "stable"));
        ran(keys, 2, 7);
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        // Half of them are saved by the new version, the others still by the old one.
        ran(keys.subList(0, 15), 3, 1);
        assertEquals(v2[1], field(operate(0, "promote"), "after_restart"));
        endProcess();
        Files.delete(Path.of(v2[0]));       // the store has its own copy

        process("build-1", null, () -> { });
        assertEquals(SHARDS, onNew(), "from the first message on");
        String now = ask("inspect");
        assertEquals(v2[1], field(now, "stable"));
        assertEquals(v2[1], field(now, "after_restart"));
        assertEquals("0", field(now, "stable_unhealthy"));
        ran(keys.subList(15, 30), 3, 1);
        ran(keys, 4, 1);
        until("the built-in version leaves", () -> h.table.nodes().size() == 2 && closed.equals(Set.of("a", "b")));
        assertNull(target.problem());
        // The next deploy starts from there.
        stage(0, "crash");
        operate(0, "abort");
        ran(keys, 5, 1);
        endProcess();

        // Another build runs its own version, which here can read what the promoted one saved.
        process("build-2", AttoDurableKeyedActorsGuestTest.version("v2"), () -> { });
        assertEquals("host", field(ask("inspect"), "stable"));
        ran(keys, 6, 5);
        assertEquals(List.of(), reports);
    }

    private List<String> records() throws IOException {
        try (var files = Files.list(base.folder.resolve("store"))) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".record")).sorted().toList();
        }
    }

    /** The process ends while this share of the shards runs a version that nobody promoted. */
    private void endDuringATrial(int percent) throws Exception {
        List<String> keys = IntStream.range(0, 30).mapToObj(i -> "k" + i).toList();
        String[] v2 = image("v2");
        endProcess();
        process("build-1", null, () -> { });
        ran(keys, 1, 7);
        stage(0, "v2");
        assertEquals(List.of("counters+" + v2[1] + ".record"), records());
        operate(0, "traffic", "--percent", "" + percent);
        int share = (SHARDS * percent + 99) / 100;
        until("moved", () -> onNew() == share);
        for (String key : keys) h.tell(key, "m2", 1L);
        until("message 2", () -> keys.stream().allMatch(key -> h.out(key).size() == 2));
        endProcess();
        Files.delete(Path.of(v2[0]));

        process("build-1", null, () -> { });
        assertEquals("host", field(ask("inspect"), "stable"));
        assertEquals(0, onNew());
        for (String key : keys) h.tell(key, "m3", 1L);
        until("they go on", () -> keys.stream().allMatch(key -> !h.out(key).isEmpty()));
        for (String key : keys) assertTrue(h.out(key).getLast().startsWith("m3/0=303"), h.out(key)::toString);
        until("it leaves", () -> h.table.nodes().equals(Set.of("a", "b")) && field(ask("inspect"), "images").equals("0"));
        endProcess();
        assertEquals(List.of(), records());

        process("build-1", null, () -> { });
        assertEquals(Set.of("a", "b"), h.table.nodes());
        ran(keys.subList(0, 1), 4, h.table.shardOf(keys.getFirst()) < share ? 5 : 7);
        assertEquals(List.of(), reports);
    }

    @Test void keysSavedByAVersionThatWasBeingTriedGoOnAfterACrash() throws Exception { endDuringATrial(100); }
    @Test void aCrashAtAPartOfTheTrafficLeavesNoKeyBehind() throws Exception { endDuringATrial(30); }
    @Test void aCrashBeforeAnyTrafficLeavesNothingBehind() throws Exception { endDuringATrial(0); }

    @Test void aTrialOnTopOfAPromotedVersionEndsWithTheProcess() throws Exception {
        List<String> keys = IntStream.range(0, 30).mapToObj(i -> "k" + i).toList();
        endProcess();
        process("build-1", null, () -> { });
        ran(keys, 1, 7);
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        operate(0, "promote");
        assertEquals(List.of("counters.record"), records(), "a recorded promotion ends the trial");
        ran(keys, 2, 1);
        until("the built-in version leaves", () -> h.table.nodes().size() == 2);
        stage(0, "crash");
        operate(0, "traffic", "--percent", "30");
        assertEquals(2, records().size());
        endProcess();

        process("build-1", null, () -> { });
        assertEquals(SHARDS, onNew());
        ran(keys, 3, 1);
        until("both others leave", () -> h.table.nodes().size() == 2 && field(ask("inspect"), "images").equals("1"));
        endProcess();
        assertEquals(List.of("counters.record"), records());
        assertEquals(List.of(), reports);
    }

    @Test void aTriedVersionThatIsGoneIsReportedAndCanBeStagedAgain() throws Exception {
        List<String> keys = IntStream.range(0, 30).mapToObj(i -> "k" + i).toList();
        String[] v2 = image("v2");
        endProcess();
        process("build-1", null, () -> { });
        ran(keys, 1, 7);
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        ran(keys, 2, 1);
        endProcess();
        Files.delete(base.folder.resolve("store").resolve(v2[1] + ".image"));

        process("build-1", null, () -> { });
        assertEquals(1, reports.size(), reports::toString);
        assertTrue(reports.getFirst().contains("cannot be taken back"), reports::toString);
        for (String key : keys) h.tell(key, "m3", 1L);
        for (String key : keys) h.awaitStopped(key);
        assertEquals(List.of("counters+" + v2[1] + ".record"), records());
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        operate(0, "promote");
        assertEquals(List.of("counters.record"), records());
    }

    @Test void signedVersionsOfSavedActorsSurviveARestart() throws Exception {
        List<String> keys = IntStream.range(0, 10).mapToObj(i -> "k" + i).toList();
        AttoDeployTestKey ours = new AttoDeployTestKey("counters"), theirs = new AttoDeployTestKey("counters");
        String[] v2 = image("v2");
        endProcess();
        trust = AttoDeployTestKey.trust(base.folder.resolve("keys"), ours.line("ours"));
        process("build-1", null, () -> { });
        ran(keys, 1, 7);
        String[] id = field(ask("issue", "counters"), "operation").split(":");
        String epoch = field(ask("inspect"), "epoch");
        assertEquals("only signed images are taken here", field(ask("stage", "counters", id[0], id[1], epoch, v2[1], v2[0]), "error"));
        assertEquals("no trusted key signed this image for this cohort",
                field(ask("stage", "counters", id[0], id[1], epoch, v2[1], v2[0], "signature:" + theirs.sign(v2[1])), "error"));
        assertEquals(0, loads.get(), "nothing was loaded");
        String reply = ask("stage", "counters", id[0], id[1], epoch, v2[1], v2[0], "signature:" + ours.sign(v2[1]));
        assertTrue(reply.startsWith("atto-deploy-control/1\t0\t"), reply);
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        assertEquals(v2[1], field(operate(0, "promote"), "after_restart"));
        endProcess();

        process("build-1", null, () -> { });
        assertEquals(SHARDS, onNew());
        assertEquals(v2[1], field(ask("inspect"), "stable"));
        endProcess();
        assertEquals(List.of(), reports);

        trust = AttoDeployTestKey.trust(base.folder.resolve("keys"), theirs.line("theirs"));
        process("build-1", null, () -> { });
        assertEquals(0, onNew());
        assertEquals("host", field(ask("inspect"), "stable"));
        assertEquals(List.of("actor counters starts on the program's own version: no trusted key signed the stored one"), reports);
        ran(keys, 2, 7);
    }

    @Test void aTableInUseStaysOnItsVersion() throws Exception {
        endProcess();
        process("build-1", null, () -> { });
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        operate(0, "promote");
        endProcess();
        process("build-1", null, () -> h.tell("k", "m1", 1L));
        assertEquals(1, reports.size());
        assertTrue(reports.getFirst().contains("the actors are in use already"), reports.getFirst());
        assertEquals(0, onNew());
        assertEquals("host", field(ask("inspect"), "stable"));
        ran(List.of("k"), 2, 7);
        until("the stored version is unloaded", () -> field(ask("inspect"), "images").equals("0"));
        assertEquals(Set.of("a", "b"), h.table.nodes());
    }

    @Test void aStoredVersionThatStopsMoreActorsDoesNotStart() throws Exception {
        ran(List.of("k"), 1, 7);
        endProcess();
        process(null, null, () -> {
            Path file = base.folder.resolve("other.atto");
            Files.writeString(file, AttoDurableKeyedActorsGuestTest.COUNTER);
            Object other = target.load(file, sha(Files.readAllBytes(file))).get(60, TimeUnit.SECONDS);
            var refused = target.begin(other);
            assertEquals(AttoDeployRouteV1.INCOMPATIBLE, refused.status());
            assertEquals("1 saved actors or waiting messages do not fit it", refused.reason());
            assertEquals(Set.of("a", "b"), h.table.nodes());
            until("its nodes are closed", () -> target.retire(other) | !target.tick(0));
        });
        ran(List.of("k"), 2, 7);
    }

    @Test void aFailureWhileOldCodeLeavesIsReportedAndTriedAgain() throws Exception {
        stop = true;
        control.join();                         // this thread polls now, with its own time
        AtomicInteger failures = new AtomicInteger(1);
        Set<String> ended = ConcurrentHashMap.newKeySet();
        var own = new AttoDurableDeployTargetV1(h.table, h.nodes, this::load, node -> {
            if (failures.getAndDecrement() > 0) throw new IllegalStateException("still in use");
            ended.add(node.name());
        });
        String[] v2 = image("v2");
        Object version = own.load(Path.of(v2[0]), v2[1]).get(60, TimeUnit.SECONDS);
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.Stage(version), 1).status());
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.Abort(), 1).status());
        until("it fails", () -> own.tick(1000) && own.problem() != null);
        assertEquals("still in use", own.problem());
        for (int i = 0; i < 20; i++) assertTrue(own.tick(30_999));
        assertFalse(own.retire(version));
        assertEquals(Set.of(), ended);
        until("it is tried again", () -> !own.tick(31_000));
        assertTrue(own.retire(version));
        assertEquals(Set.of("new0a", "new0b"), ended);
        assertNull(own.problem());
        assertEquals(Set.of("a", "b"), h.table.nodes());
    }

    @Test void actorsThatStoppedOnTheNewVersionGoOnAfterARollback() throws Exception {
        stage(0, "crash");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        h.tell("k", "m1", 1L);
        h.awaitStopped("k");
        String during = ask("inspect");
        assertEquals("1", field(during, "candidate_unhealthy"));
        assertEquals("0", field(during, "stable_unhealthy"));
        operate(0, "rollback");
        operate(0, "abort");
        h.awaitOut("k", "m1/0=1015"); // 5: the new version made this actor, and it was converted back
        until("unloaded", () -> field(ask("inspect"), "images").equals("0"));
    }

    /** Such a message may have the cure for its failure in the new version. */
    @Test void actorsThatStoppedOnTheOldVersionGoOnAfterAPromote() throws Exception {
        h.store.failBeforeCommit = true;
        h.tell("k", "m1", 1L);
        h.awaitStopped("k");
        stage(0, "v2");
        operate(0, "traffic", "--percent", "100");
        until("moved", () -> onNew() == SHARDS);
        h.tell("other", "m1", 1L);
        h.awaitOut("other", "m1/0=1010");
        assertEquals(KeyState.STOPPED, h.status("k").state(), "not while the new version is tried");
        operate(0, "promote");
        h.awaitOut("k", "m1/0=1010");
        h.awaitOut("other", "m1/0=1010");
        assertEquals("0", field(ask("inspect"), "stable_unhealthy"));
    }

    @Test void actorsThatStoppedOnTheOldVersionGoOnAfterACanary() throws Exception {
        h.store.failBeforeCommit = true;
        h.tell("k", "m1", 1L);
        h.awaitStopped("k");
        stage(0, "v2");
        String[] id = issue();
        assertEquals(0, status(ask("canary-start", "counters", id[0], id[1], field(ask("inspect"), "epoch"), "10000", "1,60000,0")));
        until("moved", () -> onNew() == SHARDS);
        assertEquals(KeyState.STOPPED, h.status("k").state(), "not while the new version is tried");
        h.tell("other", "m1", 1L);
        until("promoted", () -> field(ask("inspect"), "canary").equals("promoted"));
        h.awaitOut("k", "m1/0=1010");
    }

    @Test void aRollbackDoesNotWaitForAMessageThatNeverEnds() throws Exception {
        stop = true;
        control.join();                         // this thread polls now
        base.folder = Files.createDirectory(base.folder.resolve("other"));
        var slow = base.new Host(AttoDurableKeyedActorsGuestTest.COUNTER, SHARDS);
        base.folder = base.folder.getParent();
        var own = new AttoDurableDeployTargetV1(slow.table, slow.nodes, this::load, node -> { });
        Path file = Files.writeString(base.folder.resolve("renamed.atto"), AttoDurableKeyedActorsGuestTest.RENAMED);
        Object version = own.load(file, sha(Files.readAllBytes(file))).get(60, TimeUnit.SECONDS);
        slow.tell("k", "slow", -20_000_000_000L);       // far longer than this test
        int shard = slow.table.shardOf("k");
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.Stage(version), 1).status());
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.SetTraffic(10_000), 1).status());
        until("the others moved", () -> own.tick(1) && own.state().candidateUnhealthy() == 1);
        assertTrue(slow.table.placement(shard).moving());
        assertEquals(AttoDeployRouteV1.BUSY, own.run(new AttoDeployTargetV1.Change.Promote(), 2).status());
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.SetTraffic(0), 2).status());
        assertEquals(0, own.run(new AttoDeployTargetV1.Change.Abort(), 3).status());
        until("all is in order", () -> !own.tick(1));
        assertFalse(slow.table.placement(shard).moving());
        assertEquals(Set.of("a", "b"), slow.table.nodes());
    }

    @Test void badRequestsAreRefusedAndTheNextOneIsServed() throws Exception {
        byte[] tooLong = new byte[AttoDeployEndpointV1.MAXIMUM_REQUEST + 10];
        Arrays.fill(tooLong, (byte) 'x');
        for (byte[] bad : List.of(tooLong, "atto-deploy-control/1\tinspect\nmore".getBytes(StandardCharsets.UTF_8),
                "atto-deploy-control/1\tinspect\0\n".getBytes(StandardCharsets.UTF_8),
                new byte[]{'a', (byte) 0xff, '\n'})) assertEquals("", raw(bad));
        for (String bad : List.of("", "atto-deploy-control/2\tinspect", "atto-deploy-control/1", "atto-deploy-control/1\tinspect\tx",
                "atto-deploy-control/1\tissue\tnobody", "atto-deploy-control/1\ttraffic\tcounters\t1\t0\t1\t5",
                "atto-deploy-control/1\ttraffic\tcounters\t1\t1\t1\t10001", "atto-deploy-control/1\ttraffic\tcounters\t1\t1\t-1\t5",
                "atto-deploy-control/1\ttraffic\tcounters\t99999999999999999999\t1\t1\t5",
                "atto-deploy-control/1\tcanary-start\tcounters\t1\t1\t1\t100,x\t1,1,0",
                "atto-deploy-control/1\tstage\tcounters\t1\t1\t1\tABC\t/x")) {
            String reply = raw((bad + "\n").getBytes(StandardCharsets.UTF_8));
            assertEquals(7, status(reply), bad);
            assertEquals("0", field(reply, "ran"));
        }
        // Someone connects and says nothing. Others wait for at most two seconds.
        try (SocketChannel silent = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            silent.connect(UnixDomainSocketAddress.of(socket));
            long before = System.nanoTime();
            assertEquals(0, status(ask("inspect")));
            assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(10));
        }
        assertEquals("host", field(ask("inspect"), "stable"));
        assertEquals("none", field(ask("inspect"), "candidate"));
        // What no saved actor keeps cannot come back. Nothing changes, and the operator learns why.
        String epoch = field(ask("inspect"), "epoch"), refusal = operate(1, "rollback", "--lose-changes", "5");
        assertTrue(refusal.contains("saved actors keep no state from before an upgrade"), refusal);
        assertEquals(epoch, field(ask("inspect"), "epoch"));
    }

    @Test void onlyAnUnusedPathInAPrivateFolderIsTaken() throws Exception {
        assertTrue(assertThrows(IOException.class, () -> AttoDeployEndpointV1.open(socket)).getMessage().contains("in use"));
        assertThrows(IOException.class, () -> AttoDeployEndpointV1.open(Path.of("relative")));
        assertThrows(IOException.class, () -> AttoDeployEndpointV1.open(base.folder.resolve("absent/ctl")));
        Path file = Files.writeString(base.folder.resolve("file"), "keep me");
        assertThrows(IOException.class, () -> AttoDeployEndpointV1.open(file));
        assertEquals("keep me", Files.readString(file));
        Path open = Files.createDirectory(base.folder.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwx--x---"));
        assertTrue(assertThrows(IOException.class, () -> AttoDeployEndpointV1.open(open.resolve("ctl"))).getMessage().contains("others can enter"));
        // A process that died leaves its socket.
        Path dead = base.folder.resolve("dead");
        try (var left = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) { left.bind(UnixDomainSocketAddress.of(dead)); }
        assertTrue(Files.exists(dead));
        try (var replaced = AttoDeployEndpointV1.open(dead)) { replaced.poll(0); }
        assertFalse(Files.exists(dead));
    }

    @Test void theProcessesOfAServiceAreFoundByItsName() throws Exception {
        Path all = base.folder.resolve("services");
        try (var first = AttoDeployEndpointV1.openService("orders", all); var second = AttoDeployEndpointV1.openService("orders", all)) {
            long pid = ProcessHandle.current().pid();
            assertEquals(all.resolve("orders/" + pid + ".sock"), first.path());
            assertEquals(all.resolve("orders/" + pid + "-1.sock"), second.path());
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(all.resolve("orders")));
            // One of a process that is gone, one of a live one that does not answer, and a file that is no socket.
            Process gone = new ProcessBuilder("true").start();
            gone.waitFor();
            Path dead = all.resolve("orders/" + gone.pid() + ".sock"), busy = all.resolve("orders/" + pid + "-7.sock");
            for (Path left : List.of(dead, busy))
                try (var socket = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) { socket.bind(UnixDomainSocketAddress.of(left)); }
            Path file = Files.writeString(all.resolve("orders/" + gone.pid() + "-1.sock"), "keep me");
            try (var third = AttoDeployEndpointV1.openService("orders", all)) {
                assertEquals(all.resolve("orders/" + pid + "-2.sock"), third.path());
                assertFalse(Files.exists(dead));
                assertTrue(Files.exists(busy) && Files.exists(file));
            }
            String command = System.getenv("ATTO_DEPLOY");
            if (command != null && !command.isEmpty()) {
                Files.delete(busy);
                Files.delete(file);
                var ends = new Object() { volatile boolean now; };
                Thread serving = new Thread(() -> assertDoesNotThrow(() -> { while (!ends.now) { first.poll(10); second.poll(10); } }));
                serving.start();
                ProcessBuilder inspect = new ProcessBuilder(command, "inspect", "--service", "orders").redirectErrorStream(true);
                inspect.environment().put("ATTO_DEPLOY_DIR", all.toString());
                Process run = inspect.start();
                String text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, run.waitFor(), text);
                assertTrue(text.contains(pid + "-1.sock"), text);
                ends.now = true;
                serving.join();
            }
        }
        for (String bad : List.of("", "Orders", "../x", "a/b", "-a", "a".repeat(49)))
            assertThrows(IOException.class, () -> AttoDeployEndpointV1.openService(bad, all), bad);
        Files.setPosixFilePermissions(all.resolve("orders"), PosixFilePermissions.fromString("rwxr-x---"));
        assertTrue(assertThrows(IOException.class, () -> AttoDeployEndpointV1.openService("orders", all)).getMessage().contains("others can enter"));
        Files.createSymbolicLink(all.resolve("link"), Files.createDirectory(base.folder.resolve("elsewhere")));
        assertThrows(IOException.class, () -> AttoDeployEndpointV1.openService("link", all));
    }
}
