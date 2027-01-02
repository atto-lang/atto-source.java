package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoDeployTargetV1;
import dev.oreslang.runtime.deploy.AttoDeployTestKey;
import dev.oreslang.runtime.deploy.AttoRestartDeployTargetV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Which version a process starts on, after an earlier one promoted some. The target has no actors: a version is the text of its file. */
@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
final class AttoDeployRestartV1Test {
    private static final int NEVER = Integer.MAX_VALUE;

    private static class Versions implements AttoDeployTargetV1 {
        final AttoCohortRoutingV1 routing = AttoCohortRoutingV1.open(1);
        long images = 1;
        int members;
        String stable, candidate;
        boolean canary;

        @Override public CompletableFuture<Object> load(Path path, String sha256) {
            try {
                String text = Files.readString(path);
                if (!sha(text).equals(sha256)) throw new IOException("another SHA-256");
                if (text.equals("unloadable")) throw new IOException("unloadable");
                return CompletableFuture.completedFuture(new String(text)); // each load is another handle
            } catch (IOException unusable) {
                return CompletableFuture.failedFuture(unusable);
            }
        }
        @Override public boolean retire(Object image) { return true; }
        @Override public State state() {
            return new State(routing.routingEpoch(), (int) routing.trafficBps(), stable, candidate, members, 0, 0, 0, null);
        }
        @Override public Outcome run(Change change, long epoch) {
            return Outcome.of(switch (change) {
                case Change.Stage stage -> {
                    if (stage.image().equals("misfit")) yield AttoDeployRouteV1.INCOMPATIBLE;
                    int status = routing.stage(++images, true);
                    if (status == AttoDeployRouteV1.OK) candidate = (String) stage.image();
                    yield status;
                }
                case Change.SetTraffic traffic -> routing.setTraffic(traffic.bps(), epoch);
                case Change.Promote ignored -> candidate.equals("unpromotable") ? AttoDeployRouteV1.BUSY : promote(epoch);
                case Change.Abort ignored -> {
                    int status = routing.abort(epoch);
                    if (status == AttoDeployRouteV1.OK) candidate = null;
                    yield status;
                }
                case Change.StartCanary ignored -> {
                    canary = true;
                    yield AttoDeployRouteV1.OK;
                }
                default -> AttoDeployRouteV1.INVALID_ARGUMENT;
            });
        }
        private int promote(long epoch) {
            int status = routing.promote(epoch);
            if (status == AttoDeployRouteV1.OK) {
                stable = candidate;
                candidate = null;
            }
            return status;
        }
        /** The canary promotes at its first tick. */
        @Override public boolean tick(long milliseconds) {
            if (!canary) return false;
            canary = false;
            routing.setTraffic(AttoDeployRouteV1.BUCKETS, routing.routingEpoch());
            promote(routing.routingEpoch());
            return false;
        }
    }

    private static final class Restartable extends Versions implements AttoRestartDeployTargetV1 { }

    /** One process: a control thread and its endpoint. */
    private final class Program implements AutoCloseable {
        final AttoDeployEndpointV1 endpoint = AttoDeployEndpointV1.open(root.resolve("ctl"));
        final AttoDeployOperator operator = new AttoDeployOperator(root.resolve("ctl"), "shop");
        final Versions target;
        private volatile boolean stop;
        private volatile Throwable failure;
        private final Thread control = new Thread(() -> {
            try { while (!stop) endpoint.poll(20); } catch (Throwable broken) { failure = broken; }
        });

        Program(Versions target, String type, String build, int confirm) throws IOException { this(target, type, build, confirm, null); }

        Program(Versions target, String type, String build, int confirm, Path trust) throws IOException {
            this.target = target;
            try {
                if (trust != null) endpoint.trust(trust);
                endpoint.keepPromoted(store, build, confirm, reports::add);
                assertTrue(endpoint.add("shop", type, target));
            } catch (IOException | RuntimeException failed) {
                endpoint.close();
                throw failed;
            }
            control.start();
        }
        String stage(int code, String version) throws Exception {
            return operator.operate(code, "stage", "--image", image(version).toString(), "--sha256", sha(version));
        }
        /** Returns the reply to promote. */
        String promote(String version) throws Exception {
            stage(0, version);
            operator.raw("traffic", List.of("10000"));
            return operator.raw("promote", List.of());
        }
        String after() { return operator.field("after_restart"); }
        @Override public void close() throws Exception {
            stop = true;
            control.join();
            endpoint.close();
            assertNull(failure);
        }
    }

    private final Queue<String> reports = new ConcurrentLinkedQueue<>();
    private Path root, store;

    @BeforeEach void directories() throws Exception {
        var mine = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        root = Files.createTempDirectory(Path.of("/tmp"), "atto-rst-", mine);
        store = Files.createDirectory(root.resolve("store"), mine);
    }

    @AfterEach void remove() throws Exception {
        writable(true);
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    private static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes()));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private Path image(String version) throws IOException { return Files.writeString(root.resolve(version), version); }

    private void writable(boolean yes) throws IOException {
        Files.setPosixFilePermissions(store, PosixFilePermissions.fromString(yes ? "rwx------" : "r-x------"));
    }

    private Program program(int confirm) throws IOException { return new Program(new Restartable(), "Shop", "one", confirm); }
    private Program program() throws IOException { return program(NEVER); }

    private static String record(String version, int starts) {
        return "atto-deploy-record/1\nbase\tone\ntype\tShop\nimage\t" + sha(version) + "\nstarts\t" + starts + "\nend\n";
    }
    /** Without the operation, whose ID is another one in every process. */
    private String record() throws IOException { return Files.readString(store.resolve("shop.record")).replaceFirst("operation\t.*\n", ""); }
    private void promoted(String version) throws Exception { try (Program first = program()) { first.promote(version); } }

    private Set<String> images() throws IOException {
        try (var files = Files.list(store)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".image"))
                    .map(name -> name.substring(0, name.length() - 6)).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static void until(java.util.concurrent.Callable<Boolean> ready) throws Exception {
        for (int i = 0; !ready.call(); i++) {
            assertTrue(i < 2000, "it took too long");
            Thread.sleep(5);
        }
    }

    // ---- Tests ----

    @Test void theNextProcessStartsOnWhatWasPromoted() throws Exception {
        try (Program first = program()) {
            assertNull(first.target.stable);
            assertEquals("host", first.after());
            first.stage(0, "v2");
            assertEquals("host", first.after(), "staged is not promoted");
            first.operator.raw("traffic", List.of("10000"));
            String reply = first.operator.raw("promote", List.of());
            assertTrue(reply.contains("\nstable\t" + sha("v2") + "\nafter_restart\t" + sha("v2") + "\nend\n"), reply);
            assertEquals(record("v2", 0), record());
            // The file may go: the store has a copy.
            Files.delete(root.resolve("v2"));
        }
        try (Program next = program()) {
            assertEquals("v2", next.target.stable);
            assertEquals(record("v2", 1), record(), "counted before the image was loaded");
            assertEquals(sha("v2"), next.operator.field("stable"));
            assertEquals(sha("v2"), next.after());
            assertEquals("1", next.operator.field("unconfirmed_starts"));
            // The copy of the version before it goes once nothing needs it.
            next.promote("v3");
            assertEquals(record("v3", 0), record());
            assertEquals("", next.operator.field("unconfirmed_starts"));
            until(() -> images().equals(Set.of(sha("v3"))));
        }
        assertEquals(List.of(), List.copyOf(reports));
    }

    @Test void onlySignedVersionsAreTaken() throws Exception {
        AttoDeployTestKey ours = new AttoDeployTestKey("shop"), next = new AttoDeployTestKey("shop"), theirs = new AttoDeployTestKey("shop");
        Path one = AttoDeployTestKey.trust(root.resolve("1"), "# who may deploy", "", ours.line("ours")),
                both = AttoDeployTestKey.trust(root.resolve("2"), ours.line("ours"), next.line("next")),
                others = AttoDeployTestKey.trust(root.resolve("3"), next.line("next"));
        String v2 = sha("v2"), v3 = sha("v3"), path = image("v2").toString(), good = ours.sign(v2);
        try (Program first = signed(one)) {
            assertEquals("1", first.operator.field("trusted_keys"));
            String[] id = first.operator.ask("issue", "shop").lines().filter(line -> line.startsWith("operation\t")).findFirst().orElseThrow()
                    .substring("operation\t".length()).split(":");
            java.util.function.Function<List<String>, String> stage = options -> {
                List<String> fields = new ArrayList<>(List.of("stage", "shop", id[0], id[1], "1", v2, path));
                fields.addAll(options);
                return first.operator.ask(fields.toArray(String[]::new));
            };
            for (List<String> options : List.of(List.<String>of(), List.of("signature:" + theirs.sign(v2)), List.of("signature:" + ours.sign(v2, "Shop")),
                    List.of("signature:" + ours.sign(v3)), List.of("signature:" + good.substring(2)), List.of("signature:" + good.toUpperCase()),
                    List.of("signature:" + "0".repeat(128)))) {
                String reply = stage.apply(options);
                assertTrue(reply.startsWith("atto-deploy-control/1\t" + AttoDeployRouteV1.INVALID_ARTIFACT + "\t") && reply.contains("\nran\t0\n")
                        && reply.contains("\nerror\t" + (options.isEmpty() ? "only signed images are taken here" : "no trusted key signed this image for this cohort") + "\n"), reply);
            }
            for (List<String> options : List.of(List.of("signature:"), List.of("signature:" + good, "signature:" + good), List.of(good), List.of("")))
                assertTrue(stage.apply(options).startsWith("atto-deploy-control/1\t" + AttoDeployRouteV1.INVALID_ARGUMENT + "\t"), () -> "" + options);
            assertEquals("0", first.operator.field("images"), "nothing was loaded");
            // None of that used the operation up. A request that is sent again needs its signature again.
            String reply = stage.apply(List.of("signature:" + good));
            assertTrue(reply.startsWith("atto-deploy-control/1\t0\t") && reply.contains("\nreplayed\t0\n"), reply);
            assertTrue(stage.apply(List.of()).startsWith("atto-deploy-control/1\t" + AttoDeployRouteV1.INVALID_ARTIFACT + "\t"));
            reply = stage.apply(List.of("signature:" + good));
            assertTrue(reply.startsWith("atto-deploy-control/1\t0\t") && reply.contains("\nreplayed\t1\n"), reply);
            // Only stage needs a key.
            first.operator.raw("traffic", List.of("10000"));
            first.operator.raw("promote", List.of());
            assertEquals(v2, first.after());
            assertEquals(record("v2", 0).replace("end\n", "signature\t" + good + "\nend\n"), record());
            if (!Objects.requireNonNullElse(System.getenv("ATTO_DEPLOY"), "").isEmpty()) {
                first.stage(2, "v3"); // refused before it is sent
                first.operator.operate(0, "stage", "--image", image("v3").toString(), "--sha256", v3, "--sign-with", ours.pem(root.resolve("key.pem")).toString());
                first.operator.operate(0, "abort");
            }
        }
        // A start without keys keeps the signature, and the next one with keys still takes it.
        for (Path trust : java.util.Arrays.asList(one, both, null, one)) {
            try (Program later = signed(trust)) {
                assertEquals("v2", later.target.stable);
                assertEquals(v2, later.after());
            }
            Files.writeString(store.resolve("shop.record"), record().replaceFirst("starts\t\\d+", "starts\t0"));
        }
        assertEquals(List.of(), List.copyOf(reports));
        String kept = record();
        String[] untrusted = {kept, record("v2", 0), kept.replace(good, theirs.sign(v2)), record("v3", 0).replace("end\n", "signature\t" + good + "\nend\n")};
        for (int at = 0; at < untrusted.length; at++) {
            Files.writeString(store.resolve("shop.record"), untrusted[at]);
            try (Program later = signed(at == 0 ? others : one)) {
                assertNull(later.target.stable, "record " + at);
                assertEquals("host", later.after());
                assertEquals("", later.operator.field("unconfirmed_starts"));
            }
            assertEquals(untrusted[at], record(), "it is not damaged");
            assertEquals(List.of("actor shop starts on the program's own version: no trusted key signed the stored one"), List.copyOf(reports));
            reports.clear();
        }
    }

    private Program signed(Path trust) throws IOException { return new Program(new Restartable(), "Shop", "one", NEVER, trust); }

    @Test void withoutTrustedKeysASignatureIsRefused() throws Exception {
        try (Program program = program()) {
            assertEquals("0", program.operator.field("trusted_keys"));
            String reply = program.operator.raw("stage", List.of(sha("v2"), image("v2").toString(), "signature:" + new AttoDeployTestKey("shop").sign(sha("v2"))));
            assertTrue(reply.startsWith("atto-deploy-control/1\t" + AttoDeployRouteV1.INVALID_ARGUMENT + "\t")
                    && reply.contains("\nerror\tno keys are trusted here, so the signature cannot be checked\n"), reply);
            assertThrows(IllegalStateException.class, () -> program.endpoint.trust(AttoDeployTestKey.trust(root.resolve("late"), new AttoDeployTestKey("shop").line("late"))));
        }
    }

    @Test void aVersionThatNeverStartsWellIsGivenUp() throws Exception {
        promoted("v2");
        for (int start = 1; start <= 3; start++) {
            try (Program bad = program()) {
                assertEquals("v2", bad.target.stable);
                assertEquals(start < 3 ? sha("v2") : "host", bad.after());
                assertEquals("" + start, bad.operator.field("unconfirmed_starts"));
            }
        }
        try (Program fourth = program()) {
            assertNull(fourth.target.stable);
            assertEquals("host", fourth.after());
            assertEquals(record("v2", 3), record());
            assertEquals(1, reports.size());
            fourth.promote("v2");
            assertEquals(record("v2", 0), record(), "promoting it again starts over");
            assertEquals(sha("v2"), fourth.after());
        }
        try (Program fifth = program()) { assertEquals("v2", fifth.target.stable); }
    }

    @Test void aGoodStartResetsTheCount() throws Exception {
        promoted("v2");
        for (int start = 0; start < 5; start++) {
            try (Program good = program(50)) {
                assertEquals("v2", good.target.stable);
                until(() -> record().equals(record("v2", 0)));
            }
        }
        for (int start = 0; start < 5; start++) {
            // As at the end of a program that returns 0.
            try (Program good = program()) { good.endpoint.confirmStart(); }
            assertEquals(record("v2", 0), record());
        }
        assertEquals(List.of(), List.copyOf(reports));
    }

    @Test void aCanaryIsRecordedToo() throws Exception {
        try (Program first = program()) {
            first.stage(0, "v2");
            first.operator.raw("canary-start", List.of("10000", "1,1000,0"));
            until(() -> Files.exists(store.resolve("shop.record")));
            assertEquals(sha("v2"), first.after());
        }
        assertEquals(record("v2", 0), record());
    }

    /** An ID of an earlier process, as namespace and sequence. */
    private static String[] id(String reply) { return field(reply, "operation").split(":"); }

    private static String field(String reply, String key) {
        for (String line : reply.split("\n")) if (line.startsWith(key + "\t")) return line.substring(key.length() + 1);
        return "";
    }

    private static void recalled(Program program, String[] id, String kind, String version) throws Exception {
        assertEquals("atto-deploy-control/1\t0\tOK\nran\t1\nreplayed\t1\nkind\t" + kind + "\noperation\t" + id[0] + ":" + id[1]
                + "\nresult\tOK\nbefore_restart\t1\nstable\t" + sha(version) + "\nafter_restart\t" + sha(version) + "\n",
                program.operator.ask("receipt", "shop", id[0], id[1]).replaceFirst("unconfirmed_starts\t.*\n", "").replaceFirst("end\n$", ""));
    }

    private static void answers(Program program, String status, String... request) throws Exception {
        String reply = program.operator.ask(request);
        assertTrue(reply.startsWith("atto-deploy-control/1\t" + status + "\n"), reply);
        assertEquals("0", field(reply, "ran"), reply);
    }

    @Test void theReceiptOfTheLastPromotionSurvivesARestart() throws Exception {
        String[] traffic, promote, canary;
        String epoch;
        try (Program first = program()) {
            first.stage(0, "v2");
            traffic = id(first.operator.raw("traffic", List.of("10000")));
            epoch = first.operator.field("epoch");
            String reply = first.operator.raw("promote", List.of());
            assertEquals("", field(reply, "before_restart"));
            promote = id(reply);
        }
        assertTrue(Files.readString(store.resolve("shop.record")).endsWith("\noperation\t" + promote[0] + ":" + promote[1] + "\tpromote\t" + epoch + "\nend\n"));
        for (int confirm : new int[] { NEVER, 1 }) {
            try (Program next = program(confirm)) {
                recalled(next, promote, "promote", "v2");
                if (confirm == NEVER) continue;
                until(() -> next.operator.field("unconfirmed_starts").isEmpty());
                recalled(next, promote, "promote", "v2");
            }
        }
        try (Program next = program()) {
            String before = next.operator.field("epoch"), other = Long.toString(Long.parseLong(epoch) + 1);
            assertEquals("1", field(next.operator.ask("promote", "shop", promote[0], promote[1], epoch), "replayed"), "sent again");
            answers(next, "11\tOPERATION_CONFLICT", "promote", "shop", promote[0], promote[1], other);
            answers(next, "11\tOPERATION_CONFLICT", "abort", "shop", promote[0], promote[1], epoch);
            answers(next, "13\tOUTCOME_UNKNOWN", "receipt", "shop", traffic[0], traffic[1]);
            assertEquals(before, next.operator.field("epoch"), "nothing ran");
            next.stage(0, "v3");
            canary = id(next.operator.raw("canary-start", List.of("10000", "1,1000,0")));
            until(() -> next.after().equals(sha("v3")));
        }
        try (Program last = program()) {
            recalled(last, canary, "canary-start", "v3");
            answers(last, "13\tOUTCOME_UNKNOWN", "canary-start", "shop", canary[0], canary[1], "1", "10000", "1,1000,0");
            answers(last, "13\tOUTCOME_UNKNOWN", "receipt", "shop", promote[0], promote[1]);
        }
        String good = Files.readString(store.resolve("shop.record"));
        for (String text : List.of(good.replace("\tcanary-start\t", "\tabort\t"), good.replace("operation\t", "operation\t0"), good.replace(":", ":0"),
                good.replaceFirst(":[0-9]+", ":0"), good.replaceFirst(":[0-9]+", ":99999999999999999999"), good.replace("\nend\n", "\tmore\nend\n"))) {
            Files.writeString(store.resolve("shop.record"), text);
            try (Program next = program()) { assertNull(next.target.stable, text); }
        }
        Files.writeString(store.resolve("shop.record"), good);
        try (Program next = program()) { recalled(next, canary, "canary-start", "v3"); }
    }

    @Test void anotherBuildForgetsWhatWasPromoted() throws Exception {
        promoted("v2");
        try (Program other = new Program(new Restartable(), "Shop", "two", NEVER)) {
            assertNull(other.target.stable);
            assertEquals("host", other.after());
            assertFalse(Files.exists(store.resolve("shop.record")));
            assertEquals(Set.of(), images());
        }
        try (Program back = program()) { assertNull(back.target.stable, "also if the build comes back"); }
        assertEquals(List.of(), List.copyOf(reports));
    }

    @Test void whatIsDamagedIsNeverRun() throws Exception {
        List<String> damaged = new ArrayList<>();
        String good = record("v2", 0);
        for (int length = 0; length < good.length(); length++) damaged.add(good.substring(0, length));
        damaged.addAll(List.of(good + "\n", good.replace("\t0\n", "\t00\n"), good.replace("\t0\n", "\t99999999999999999999\n"),
                good.toUpperCase(java.util.Locale.ROOT), good.replace("record/1", "record/2"), good + "x".repeat(2000)));
        promoted("v2");
        for (String text : damaged) {
            Files.writeString(store.resolve("shop.record"), text);
            reports.clear();
            try (Program next = program()) {
                assertNull(next.target.stable, text);
                assertEquals("unknown", next.after(), text);
                assertEquals(1, reports.size());
                assertEquals(Set.of(sha("v2")), images(), "a damaged record might name any image");
            }
        }
        try (Program next = program()) {
            next.promote("v2");
            assertEquals(sha("v2"), next.after(), "the next promote repairs it");
        }
        Files.writeString(store.resolve(sha("v2") + ".image"), "v3");
        reports.clear();
        try (Program next = program()) { assertNull(next.target.stable); }
        assertEquals(1, reports.size());
    }

    @Test void aVersionThatDoesNotFitStartsTheBuiltInOne() throws Exception {
        promoted("v2");
        for (String version : new String[]{"misfit", "unloadable", "unpromotable"}) {
            image(version);
            Files.copy(root.resolve(version), store.resolve(sha(version) + ".image"));
            Files.writeString(store.resolve("shop.record"), record(version, 0));
            reports.clear();
            try (Program next = program()) {
                assertNull(next.target.stable);
                assertNull(next.target.candidate);
                assertEquals(0, next.target.routing.trafficBps());
                assertEquals(1, reports.size());
                until(() -> next.operator.field("images").equals("0"));
            }
        }
        Files.writeString(store.resolve("shop.record"), record("v2", 0));
        reports.clear();
        try (Program renamed = new Program(new Restartable(), "Other", "one", NEVER)) { assertNull(renamed.target.stable); }
        assertEquals(1, reports.size());
    }

    @Test void aStoreThatCannotBeWritten() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("user.name").equals("root"), "root can write anywhere");
        try (Program first = program()) {
            writable(false);
            String refused = first.stage(1, "v2");
            assertTrue(refused.contains("RESOURCE_LIMIT") && refused.contains("could not be stored"), refused);
            writable(true);
            first.stage(0, "v2");
            first.operator.raw("traffic", List.of("10000"));
            writable(false);
            String reply = first.operator.raw("promote", List.of());
            assertTrue(reply.contains("\nstable\t" + sha("v2") + "\nafter_restart\thost\n"), reply);
            assertEquals("host", first.after());
            assertEquals(1, reports.size(), "reported once");
            writable(true);
            assertEquals(sha("v2"), first.after(), "tried again at the next request");
        }
        assertEquals(record("v2", 0), record());
        writable(false);
        reports.clear();
        // A start that cannot be counted does not run the version.
        try (Program next = program()) { assertNull(next.target.stable); }
        assertEquals(1, reports.size());
        writable(true);
        try (Program next = program()) { assertEquals("v2", next.target.stable); }
    }

    @Test void anOperatorsFileThatIsUnusable() throws Exception {
        try (Program first = program()) {
            image("v2");
            String[][] bad = {{root.resolve("none").toString(), sha("v2")}, {root.toString(), sha("v2")}, {root.resolve("v2").toString(), sha("v3")}};
            for (String[] file : bad)
                assertTrue(first.operator.raw("stage", List.of(file[1], file[0])).contains("INVALID_ARTIFACT")); // the command does not send these
            first.stage(1, "unloadable");
            until(() -> images().isEmpty());
        }
    }

    @Test void onlyOneProcessUsesTheStore() throws Exception {
        try (Program first = program(); AttoDeployEndpointV1 second = AttoDeployEndpointV1.open(root.resolve("second"))) {
            for (int i = 0; i < 2; i++)
                assertTrue(assertThrows(IOException.class, () -> second.keepPromoted(store, "one", 1, reports::add)).getMessage().contains("another process"));
            assertThrows(IOException.class, () -> second.keepPromoted(Path.of("store"), "one", 1, reports::add));
            assertThrows(IllegalArgumentException.class, () -> second.keepPromoted(store, "no name", 1, reports::add));
            first.promote("v2");
        }
        Files.setPosixFilePermissions(store, PosixFilePermissions.fromString("rwxr-x---"));
        assertThrows(IOException.class, this::program, "others can enter it");
    }

    /** Such as saved actors, until their target says that it can begin on a version. */
    @Test void aTargetThatCannotBeginIsNotStored() throws Exception {
        for (int start = 0; start < 2; start++) {
            try (Program first = new Program(new Versions(), "Shop", "one", NEVER)) {
                assertNull(first.target.stable);
                first.promote("v2");
                assertEquals("host", first.after());
            }
        }
        assertFalse(Files.exists(store.resolve("shop.record")));
        assertEquals(Set.of(), images());
    }

    @Test void aTargetWithMembersStartsAsItWasBuilt() throws Exception {
        promoted("v2");
        Versions running = new Restartable();
        running.members = 1;
        try (Program late = new Program(running, "Shop", "one", NEVER)) { assertNull(late.target.stable); }
        assertEquals(1, reports.size());
        assertTrue(reports.peek().contains("there are actors already"), reports.peek());
    }
}
