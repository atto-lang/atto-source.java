package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoDeployTargetV1;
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

        Program(Versions target, String type, String build, int confirm) throws IOException {
            this.target = target;
            try {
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
    private String record() throws IOException { return Files.readString(store.resolve("shop.record")); }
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
                assertTrue(first.operator.operate(1, "stage", "--image", file[0], "--sha256", file[1]).contains("INVALID_ARTIFACT"));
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
