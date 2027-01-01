package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static dev.oreslang.runtime.AttoActorCohortGuestTest.*;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.NO_ELIGIBLE_ROUTE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static org.junit.jupiter.api.Assertions.*;

/** An operator changes the code of the actors of an {@link AttoActorCohortV1} through the control socket. */
@Timeout(180)
@DisabledOnOs(OS.WINDOWS)
final class AttoCohortDeployGuestTest {
    private static final int MEMBERS = 40;
    private static final String CRASHING = counter("", """
            self.send(Integer.div_trunc(1, mail.value - mail.value));""");
    private static final Map<String, String> SOURCES = Map.of(
            "v2", V2, "unhealthy", V3_UNHEALTHY, "crash", CRASHING, "one-way", V4_NEW_FIELD,
            "other", V1.replace("Counter", "Gauge"));

    private final Host host = new Host();
    /** By SHA-256. Linked before any actor runs: later the context belongs to the actors' threads. */
    private final Map<String, ActorRuntime.ActorCodeExecutor> linked = new HashMap<>();
    /** Linked once. A second link finds the same program only while the engine still caches its source. */
    private ActorRuntime.ActorCodeExecutor v1;
    private final Map<Long, Long> totals = new HashMap<>();
    private Path root;
    private AttoActorCohortV1 cohort;
    private AttoDeployEndpointV1 endpoint;
    private AttoDeployOperator operator;
    private Thread control;
    private volatile boolean stop;
    private volatile Throwable failure;

    @BeforeEach void start() throws Exception {
        // Short, because a socket path may have about 100 bytes, and private to this user.
        root = Files.createTempDirectory(Path.of("/tmp"), "atto-coh-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        for (var version : SOURCES.entrySet()) {
            Path file = root.resolve(version.getKey() + ".atto");
            Files.writeString(file, version.getValue());
            linked.put(sha(file), host.link(version.getKey() + ".atto", version.getValue()));
        }
        v1 = host.link("v1.atto", V1);
        cohort = host.open(v1);
        for (long key = 1; key <= MEMBERS; key++) {
            host.add(cohort, key);
            totals.put(key, 0L);
        }
        endpoint = AttoDeployEndpointV1.open(root.resolve("ctl"));
        assertTrue(endpoint.add("counters", "Counter", new AttoCohortDeployTargetV1(cohort, this::load, null)));
        operator = new AttoDeployOperator(root.resolve("ctl"), "counters");
        control = new Thread(() -> {
            try {
                while (!stop) endpoint.poll(100);
            } catch (Throwable broken) {
                failure = broken;
            }
        }, "control");
        control.start();
    }

    @AfterEach void end() throws Exception {
        stop = true;
        control.join();
        endpoint.close();
        host.close();
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
        assertNull(failure);
    }

    private CompletableFuture<ActorRuntime.ActorCodeExecutor> load(Path path, String sha256) {
        try {
            if (!sha(path).equals(sha256)) throw new IOException("the file does not have this SHA-256");
            return CompletableFuture.completedFuture(linked.get(sha256));
        } catch (Exception unusable) {
            return CompletableFuture.failedFuture(unusable);
        }
    }

    private static String sha(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private String stage(int code, String name) throws Exception {
        Path file = root.resolve(name + ".atto");
        return operator.operate(code, "stage", "--image", file.toString(), "--sha256", sha(file));
    }

    /** Each actor gets a 1 and answers with its total. Returns how many of them counted double. */
    private int round() throws Exception {
        int twice = 0;
        for (long key : totals.keySet()) assertEquals(OK, cohort.send(key, 1L));
        for (long key : totals.keySet()) {
            long answer = nextOutput(cohort.member(key).ref()), added = answer - totals.get(key);
            assertTrue(added == 1 || added == 2, "key " + key + " lost its state: " + answer);
            if (added == 2) twice++;
            totals.put(key, answer);
        }
        return twice;
    }

    private void until(String what, java.util.function.BooleanSupplier ready) throws Exception {
        await(what, () -> {
            assertNull(failure);
            return ready.getAsBoolean();
        });
    }

    private boolean at(String key, String value) { return operator.field(key).equals(value); }

    private int onCandidate() { return Integer.parseInt(operator.field("on_candidate")); }

    @Test void newActorsStartOnWhatAnEarlierProcessPromoted() throws Exception {
        Path store = Files.createDirectory(root.resolve("store"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        for (int process = 0; process < 2; process++) {
            AttoActorCohortV1 kept = host.open(v1);
            Path socket = root.resolve("kept");
            try (var second = AttoDeployEndpointV1.open(socket)) {
                second.keepPromoted(store, "one", 60_000, line -> fail(line));
                assertTrue(second.add("kept", "Counter", new AttoCohortDeployTargetV1(kept, this::load, null)));
                var ended = new java.util.concurrent.atomic.AtomicBoolean();
                Thread polls = Thread.ofPlatform().start(() -> {
                    try { while (!ended.get()) second.poll(20); } catch (IOException broken) { failure = broken; }
                });
                try {
                    host.add(kept, 1);
                    assertEquals(OK, kept.send(1, 1L));
                    assertEquals(process == 0 ? 1 : 2, nextOutput(kept.member(1).ref()), "the new version counts double");
                    var it = new AttoDeployOperator(socket, "kept");
                    Path v2 = root.resolve("v2.atto");
                    assertEquals(process == 0 ? "host" : sha(v2), it.field("stable"));
                    if (process == 1) continue;
                    it.operate(0, "stage", "--image", v2.toString(), "--sha256", sha(v2));
                    it.operate(0, "traffic", "--percent", "100");
                    await("the actor has switched", () -> it.field("candidate_unhealthy").equals("0"));
                    it.operate(0, "promote");
                    assertEquals(sha(v2), it.field("after_restart"));
                } finally {
                    ended.set(true);
                    polls.join();
                }
            }
        }
    }

    @Test void trafficMovesActorsAndBackWithTheirState() throws Exception {
        assertEquals(0, round());
        assertTrue(stage(1, "other").contains("INCOMPATIBLE"));
        stage(0, "v2");
        operator.operate(0, "traffic", "--percent", "50");
        until("they have moved", cohort::converged);
        int half = onCandidate();
        assertTrue(half > 0 && half < MEMBERS);
        assertEquals(half, round());
        operator.operate(0, "rollback");
        until("they are back", cohort::converged);
        assertEquals(0, round());
        operator.operate(0, "abort");
        until("the image is unloaded", () -> at("images", "0"));

        stage(0, "v2");
        operator.operate(0, "traffic", "--percent", "100");
        operator.operate(0, "promote");
        until("they have moved", cohort::converged);
        assertEquals(MEMBERS, round());
        assertEquals("1", operator.field("images"));
        assertEquals(String.valueOf(MEMBERS), operator.field("members"));
    }

    @Test void aHeldCanaryGoesOnOnlyWhenTold() throws Exception {
        stage(0, "v2");
        assertTrue(operator.raw("canary-start", List.of("2500,10000", "1,60000,0,held")).contains("\tOK\n"));
        until("they have moved", cohort::converged);
        int first = onCandidate();
        assertTrue(first > 0 && first < MEMBERS);
        assertFalse(at("canary_waiting", "1"), "no actor has run it yet");
        assertEquals(first, round());
        until("the step has passed", () -> at("canary_waiting", "1"));
        assertEquals("1/2", operator.field("canary_step"));
        assertTrue(operator.raw("canary-continue", List.of()).contains("\tOK\n"));
        until("the next step", () -> at("canary_step", "2/2") && cohort.converged());
        assertEquals(MEMBERS, round());
        until("the step has passed", () -> at("canary_waiting", "1"));
        assertTrue(operator.raw("canary-continue", List.of()).contains("\tOK\n"));
        until("it is promoted", () -> at("canary", "promoted"));
        assertEquals(MEMBERS, round());
        assertNotEquals("host", operator.field("stable"));
        assertEquals("none", operator.field("candidate"));
    }

    @Test void aCrashRollsTheCanaryBack() throws Exception {
        round();
        stage(0, "crash");
        Thread sender = new Thread(() -> {
            try {
                until("the canary runs", () -> cohort.canaryReport().onCandidate() > 0 && cohort.converged());
                for (long key : totals.keySet()) if (cohort.member(key).onCandidate()) { cohort.send(key, 1L); break; }
            } catch (Throwable broken) {
                failure = broken;
            }
        });
        sender.start();
        operator.operate(1, "canary", "--steps", "25,100", "--samples", "1000000", "--step-timeout", "60");
        sender.join();
        until("the image is unloaded", () -> at("canary", "rolled-back") && at("images", "0"));
        var ended = cohort.members().stream().filter(AttoActorCohortV1.Member::terminated).toList();
        assertEquals(1, ended.size());
        assertEquals("1", operator.field("stable_unhealthy"));
        long key = ended.getFirst().key();
        assertEquals(NO_ELIGIBLE_ROUTE, cohort.send(key, 1L));
        host.spawned.add(cohort.restartMember(key, ended.getFirst().ref()).replacement());
        totals.put(key, 0L);
        assertEquals(0, round());
    }

    @Test void aVersionWithoutAWayBackTakesAllTrafficOrNone() throws Exception {
        round();
        stage(0, "one-way");
        assertTrue(operator.operate(1, "traffic", "--percent", "50").contains("ROLLBACK_UNAVAILABLE"));
        operator.operate(0, "traffic", "--percent", "100");
        assertTrue(operator.operate(1, "rollback").contains("ROLLBACK_UNAVAILABLE"));
        operator.operate(0, "promote");
        until("they have moved", cohort::converged);
        totals.replaceAll((key, total) -> total + 1000); // its new field
        assertEquals(0, round());
    }
}
