package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BAD_MEMBER;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BUSY;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INCOMPATIBLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.ROLLBACK_UNAVAILABLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.STALE_EPOCH;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Same-process canary deployment of real compiled .atto actors, end to end.
 * Mirrors atto-source.llvm tests/atto_actor_hot_deploy_v1_test.c: every
 * routing decision is checked by what the guest computes, not by counters.
 *
 * <p>Rollback here is called by the test after it inspects guest output. The
 * automatic controller is covered by {@link AttoActorCanaryGuestTest}.</p>
 */
@Timeout(120)
final class AttoActorCohortGuestTest {
    static final long SALT = 0xA770DE9107L;
    private static final int N = 200;

    static String counter(String fields, String receive) {
        return """
                define serial actor Counter as
                  let int count;
                %s
                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.count = 0; });
                    return;
                  }

                  receive(ActorMail<int> mail): void {
                %s
                    return;
                  }
                end

                pub routine main(): void {
                  return;
                }
                """.formatted(fields, receive);
    }

    static final String V1 = counter("", """
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count));""");
    /** Counts double. */
    static final String V2 = counter("", """
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count));""");
    /** Unhealthy: records the write, then reports it negated. */
    static final String V3_UNHEALTHY = counter("", """
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(0 - self.handle_state(critical-read |s| -> s.count));""");
    /** Crashes: every message divides by zero. */
    private static final String V_CRASHING = counter("", """
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(Integer.div_trunc(self.handle_state(critical-read |s| -> s.count), mail.value - mail.value));""");
    /** Announces the turn with 0, is busy for mail.value iterations, then replies. */
    static final String V1_SLOW = counter("", """
                self.send(0);
                let int i = mail.value;
                loop {
                  if i <= 0 then break; fi
                  set i <- i - 1;
                }
                self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                self.send(self.handle_state(critical-read |s| -> s.count));""");
    static final String V4_NEW_FIELD = counter("  let int bonus = 1000;", """
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count) + self.handle_state(critical-read |s| -> s.bonus));""");
    private static final String V5_RENAMED = V1.replace("count", "total");
    private static final String V6_OTHER_ACTOR = V1.replace("Counter", "Gauge");

    /** One context, one ActorRuntime, several independently linked code units. */
    static final class Host implements AutoCloseable {
        final Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        final List<ActorRuntime.ActorRef<Object>> spawned = new ArrayList<>();
        ActorRuntime actors;

        ActorRuntime.ActorCodeExecutor link(String unit, String source) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, unit).buildLiteral());
            context.enter();
            try {
                OresContext runtime = OresContext.get(null);
                actors = runtime.actors();
                return runtime.sourceActorExecutor(unit);
            } finally {
                context.leave();
            }
        }

        AttoActorCohortV1 open(ActorRuntime.ActorCodeExecutor stable, Duration drain) {
            return AttoActorCohortV1.open(actors, ActorRuntime.ActorKind.SHARED,
                    IsolatePolicy.developer(), "Counter", SALT, stable, drain);
        }

        AttoActorCohortV1 open(ActorRuntime.ActorCodeExecutor stable) {
            return open(stable, Duration.ofSeconds(60));
        }

        ActorRuntime.ActorRef<Object> add(AttoActorCohortV1 cohort, long key) throws Exception {
            var ref = cohort.addMember(key);
            spawned.add(ref);
            ref.ready().get(30, TimeUnit.SECONDS);
            return ref;
        }

        /** Stop actors and let carriers leave the guest before closing the context. */
        @Override public void close() throws Exception {
            try {
                for (var ref : spawned) if (ref.isAlive()) ref.stop();
                for (var ref : spawned) assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS), "actor stopped");
            } finally {
                context.close(true);
            }
        }
    }

    static long nextOutput(ActorRuntime.ActorRef<Object> ref) throws Exception {
        var step = ref.outputs().next().get(120, TimeUnit.SECONDS);
        assertFalse(step.done(), "actor output stream ended unexpectedly");
        return assertInstanceOf(Long.class, step.value().value());
    }

    static void await(String what, java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out: " + what);
            Thread.sleep(1);
        }
    }

    /** Canary set must be exactly { key : bucket < bps }, in policy and in the running code. */
    static int assertAssignment(Host host, AttoActorCohortV1 cohort, List<Long> keys, long bps,
                                        ActorRuntime.ActorCodeExecutor stable,
                                        ActorRuntime.ActorCodeExecutor candidate) throws Exception {
        await("cohort converged", cohort::converged);
        int onCandidate = 0;
        for (long key : keys) {
            var member = cohort.member(key);
            boolean expected = AttoDeployRouteV1.bucket(SALT, key) < bps;
            assertEquals(expected, member.onCandidate(), "key " + key);
            assertEquals(member.routedImage(), member.installedImage(), "key " + key);
            assertSame((expected ? candidate : stable).codeImage(),
                    host.actors.codeImageFor(member.ref()).orElseThrow(), "key " + key + " really runs it");
            if (expected) onCandidate++;
        }
        return onCandidate;
    }

    private static List<Long> keys() {
        List<Long> keys = new ArrayList<>();
        for (int i = 0; i < N; i++) keys.add(i * 7919L + 11L);
        return keys;
    }

    @Test
    void canaryPromoteUnhealthyRollbackKeepsActorsAndAcknowledgedState() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v2 = host.link("counter-v2.atto", V2);
            var v3 = host.link("counter-v3.atto", V3_UNHEALTHY);
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> keys = keys();
            Map<Long, ActorRuntime.ActorRef<Object>> refs = new HashMap<>();
            Map<Long, Long> total = new HashMap<>();
            for (long key : keys) {
                refs.put(key, host.add(cohort, key));
                total.put(key, 0L);
            }
            long imageV1 = cohort.stableImage();
            assertEquals(N, cohort.leases(imageV1));
            long pid = ProcessHandle.current().pid();
            round(refs, total, Set.of(), 1, 1, 1);

            // 1%, then 10%: only the exact key set runs v2's handler.
            assertEquals(OK, cohort.stage(v2));
            long imageV2 = cohort.candidateImage();
            assertEquals(BUSY, cohort.stage(v3), "one candidate at a time");
            assertEquals(BUSY, cohort.retireImage(imageV2), "staged, though nothing runs it yet");
            assertEquals(OK, cohort.setTraffic(100, 1));
            int onePercent = assertAssignment(host, cohort, keys, 100, v1, v2);
            assertTrue(onePercent > 0 && onePercent < N / 10, "1% canary is a few members: " + onePercent);
            round(refs, total, canary(keys, 100), 1, 2, 1);

            assertEquals(OK, cohort.setTraffic(1000, 2));
            int tenPercent = assertAssignment(host, cohort, keys, 1000, v1, v2);
            assertTrue(tenPercent > onePercent && tenPercent < N, "10% canary: " + tenPercent);
            assertEquals(STALE_EPOCH, cohort.setTraffic(2000, 2));
            round(refs, total, canary(keys, 1000), 1, 2, 1);
            assertEquals(tenPercent, cohort.leases(imageV2));
            assertEquals(N - tenPercent, cohort.leases(imageV1));

            // Full rollout and promotion; v1 can go only once nothing runs it.
            assertEquals(BUSY, cohort.retireImage(imageV1));
            assertEquals(OK, cohort.setTraffic(10_000, 3));
            assertEquals(N, assertAssignment(host, cohort, keys, 10_000, v1, v2));
            assertEquals(OK, cohort.promote(4));
            assertEquals(OK, cohort.retireImage(imageV1));
            assertEquals(BUSY, cohort.retireImage(imageV2));
            round(refs, total, Set.of(), 2, 2, 1);

            // 25% unhealthy candidate: detected from guest output, then rolled back.
            assertEquals(OK, cohort.stage(v3));
            long imageV3 = cohort.candidateImage();
            assertEquals(OK, cohort.setTraffic(2500, 5));
            int bad = assertAssignment(host, cohort, keys, 2500, v2, v3);
            assertTrue(bad > 0 && bad < N);
            Set<Long> unhealthy = round(refs, total, canary(keys, 2500), 2, 1, -1);
            assertEquals(canary(keys, 2500), unhealthy, "every unhealthy member is a canary, and vice versa");
            assertEquals(OK, cohort.setTraffic(0, 6));
            assertEquals(0, assertAssignment(host, cohort, keys, 0, v2, v3));
            assertEquals(OK, cohort.abort(7));
            assertEquals(OK, cohort.retireImage(imageV3), "nothing runs v3 any more");

            // Writes acknowledged by the bad version are kept, and v2 counts on from them.
            assertEquals(Set.of(), round(refs, total, Set.of(), 2, 2, 1));

            assertEquals(pid, ProcessHandle.current().pid());
            for (long key : keys) {
                assertSame(refs.get(key), cohort.member(key).ref(), "same incarnation throughout");
                assertTrue(refs.get(key).isAlive());
                assertEquals("", cohort.member(key).lastFailure());
            }
        }
    }

    private static Set<Long> canary(List<Long> keys, long bps) {
        Set<Long> set = new HashSet<>();
        for (long key : keys) if (AttoDeployRouteV1.bucket(SALT, key) < bps) set.add(key);
        return set;
    }

    /** One message to every actor, checking each reply. Returns the keys that reported a negative total. */
    private static Set<Long> round(Map<Long, ActorRuntime.ActorRef<Object>> refs, Map<Long, Long> total,
                                   Set<Long> canary, int stableAdds, int canaryAdds, int canarySign)
            throws Exception {
        for (var ref : refs.values()) ref.send(1L);
        Set<Long> negative = new HashSet<>();
        for (long key : refs.keySet()) {
            boolean on = canary.contains(key);
            long now = total.merge(key, (long) (on ? canaryAdds : stableAdds), Long::sum);
            long reported = nextOutput(refs.get(key));
            assertEquals(on ? canarySign * now : now, reported, "key " + key + (on ? " (canary)" : ""));
            if (reported < 0) negative.add(key);
        }
        return negative;
    }

    /** Messages sent while traffic keeps flipping are each processed exactly once, in order. */
    @Test
    void noMessageIsLostOrRepeatedWhileTrafficFlipsUnderLoad() throws Exception {
        final int messages = 3000;
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v3 = host.link("counter-v3.atto", V3_UNHEALTHY); // same arithmetic, negated reply
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> keys = keys().subList(0, 8);
            Map<Long, ActorRuntime.ActorRef<Object>> refs = new HashMap<>();
            for (long key : keys) refs.put(key, host.add(cohort, key));
            assertEquals(OK, cohort.stage(v3));

            AtomicReference<Throwable> trouble = new AtomicReference<>();
            Thread flipper = new Thread(() -> {
                try {
                    boolean on = false;
                    while (!Thread.currentThread().isInterrupted()) {
                        on = !on;
                        assertEquals(OK, cohort.setTraffic(on ? 10_000 : 0, cohort.routingEpoch()));
                        Thread.sleep(1);
                    }
                } catch (InterruptedException done) {
                    // finished
                } catch (Throwable failure) {
                    trouble.set(failure);
                }
            }, "traffic-flipper");
            flipper.start();
            int[] byV1 = new int[1], byV3 = new int[1];
            try {
                for (int m = 1; m <= messages; m++) {
                    for (var ref : refs.values()) ref.send(1L);
                    for (long key : keys) {
                        long reported = nextOutput(refs.get(key));
                        assertEquals(m, Math.abs(reported), "key " + key);
                        (reported < 0 ? byV3 : byV1)[0]++;
                    }
                }
            } finally {
                flipper.interrupt();
                flipper.join();
            }
            assertNull(trouble.get());
            assertTrue(byV1[0] > 0 && byV3[0] > 0, "both versions served: " + byV1[0] + "/" + byV3[0]);

            assertEquals(OK, cohort.setTraffic(0, cohort.routingEpoch()));
            assertEquals(0, assertAssignment(host, cohort, keys, 0, v1, v3));
            assertEquals(0, cohort.leases(cohort.candidateImage()), "no leaked leases");
            assertEquals(keys.size(), cohort.leases(cohort.stableImage()));
        }
    }

    @Test
    void crashedCanaryIsContainedAndRestartsOnTheRoutedImage() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var crashing = host.link("counter-crash.atto", V_CRASHING);
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> keys = keys();
            long canaryKey = keys.stream().filter(k -> AttoDeployRouteV1.bucket(SALT, k) < 1000).findFirst().orElseThrow();
            long stableKey = keys.stream().filter(k -> AttoDeployRouteV1.bucket(SALT, k) >= 1000).findFirst().orElseThrow();
            var failing = host.add(cohort, canaryKey);
            var sibling = host.add(cohort, stableKey);
            failing.send(5L);
            assertEquals(5L, nextOutput(failing));

            assertEquals(OK, cohort.stage(crashing));
            long imageCrashing = cohort.candidateImage();
            assertEquals(OK, cohort.setTraffic(1000, 1));
            await("canary adopted", cohort::converged);
            assertEquals(BUSY, cohort.restartMember(canaryKey, failing).status(), "still alive");

            failing.send(1L);
            assertTrue(failing.awaitTermination(30, TimeUnit.SECONDS), "a crash ends the incarnation");
            await("member marked terminated", () -> cohort.member(canaryKey).terminated());
            assertTrue(failing.failure().isPresent());
            assertEquals(0, cohort.leases(imageCrashing), "a dead incarnation holds no lease");
            sibling.send(7L);
            assertEquals(7L, nextOutput(sibling), "sibling unaffected");

            // Restarted during the canary: the key is still routed to the candidate.
            var again = cohort.restartMember(canaryKey, failing);
            assertEquals(OK, again.status());
            assertEquals(imageCrashing, again.image());
            host.spawned.add(again.replacement());
            assertNotEquals(failing.id(), again.replacement().id());
            assertEquals(BAD_MEMBER, cohort.restartMember(canaryKey, failing).status(), "stale ref refused");
            again.replacement().ready().get(30, TimeUnit.SECONDS);
            again.replacement().send(1L);
            assertTrue(again.replacement().awaitTermination(30, TimeUnit.SECONDS));
            await("second crash seen", () -> cohort.member(canaryKey).terminated());

            // Rolled back, then restarted: the new incarnation runs v1 with fresh state.
            assertEquals(OK, cohort.setTraffic(0, 2));
            var healthy = cohort.restartMember(canaryKey, again.replacement());
            assertEquals(OK, healthy.status());
            assertEquals(cohort.stableImage(), healthy.image());
            host.spawned.add(healthy.replacement());
            healthy.replacement().ready().get(30, TimeUnit.SECONDS);
            healthy.replacement().send(3L);
            assertEquals(3L, nextOutput(healthy.replacement()), "a crash loses in-memory state: 3, not 5 + 3");
            assertEquals(OK, cohort.abort(3));
            assertEquals(OK, cohort.retireImage(imageCrashing));
        }
    }

    @Test
    void schemaChangingCandidateIsPromoteAllOrAbort() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v4 = host.link("counter-v4.atto", V4_NEW_FIELD);
            AttoActorCohortV1 cohort = host.open(v1);
            assertEquals(INCOMPATIBLE, cohort.stage(host.link("counter-v5.atto", V5_RENAMED)));
            assertEquals(INCOMPATIBLE, cohort.stage(host.link("counter-v6.atto", V6_OTHER_ACTOR)));
            assertEquals(INCOMPATIBLE, cohort.stage(v1), "already stable");
            assertEquals(1, cohort.routingEpoch(), "refusals change no routing");

            List<Long> keys = keys().subList(0, 10);
            for (long key : keys) {
                var ref = host.add(cohort, key);
                ref.send(5L);
                assertEquals(5L, nextOutput(ref));
            }
            assertEquals(OK, cohort.stage(v4));
            assertEquals(ROLLBACK_UNAVAILABLE, cohort.setTraffic(100, 1), "no partial canary");
            assertEquals(OK, cohort.setTraffic(10_000, 1));
            assertEquals(keys.size(), assertAssignment(host, cohort, keys, 10_000, v1, v4));
            assertEquals(ROLLBACK_UNAVAILABLE, cohort.setTraffic(0, 2), "migrated members cannot go back");
            for (long key : keys) {
                cohort.member(key).ref().send(1L);
                assertEquals(1006L, nextOutput(cohort.member(key).ref()), "carried 5 + 1, plus new bonus 1000");
            }
            assertEquals(OK, cohort.promote(2));
        }
    }

    /** Rolled back while the move to the candidate is still draining: the actor must end up on stable. */
    @Test
    void rollbackDuringAnInFlightUpgradeIsFollowedUp() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow.atto", V1_SLOW);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            var ref = host.add(cohort, 11);
            assertEquals(OK, cohort.stage(v2));
            ref.send(5_000_000L);
            assertEquals(0L, nextOutput(ref), "the turn is running");
            assertEquals(OK, cohort.setTraffic(10_000, 1));
            assertTrue(cohort.member(11).upgrading(), "waiting for the turn to drain");
            assertEquals(1, cohort.leases(cohort.candidateImage()), "a pending route holds a lease");
            assertEquals(OK, cohort.setTraffic(0, 2));
            assertEquals(1L, nextOutput(ref));
            assertEquals(0, assertAssignment(host, cohort, List.of(11L), 0, v1, v2));
            assertEquals(0, cohort.leases(cohort.candidateImage()));
            ref.send(1L);
            assertEquals(0L, nextOutput(ref), "v1 again");
            assertEquals(2L, nextOutput(ref));
        }
    }

    /** An upgrade that cannot drain leaves the actor on v1, is visible, and is retried only on request. */
    @Test
    void drainTimeoutKeepsTheOldImageUntilReconciled() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow.atto", V1_SLOW);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1, Duration.ofMillis(20));
            long key = 11;
            var ref = host.add(cohort, key);
            assertEquals(OK, cohort.stage(v2));
            long imageV2 = cohort.candidateImage();

            ref.send(5_000_000L); // one long v1 turn
            assertEquals(0L, nextOutput(ref), "the turn is running");
            assertEquals(OK, cohort.setTraffic(10_000, 1));
            await("upgrade settled", () -> !cohort.member(key).upgrading());
            var stuck = cohort.member(key);
            assertTrue(stuck.lastFailure().contains("ROLLED_BACK_DRAIN_TIMEOUT"), stuck::lastFailure);
            assertEquals(cohort.stableImage(), stuck.installedImage());
            assertEquals(imageV2, stuck.routedImage());
            assertFalse(cohort.converged());
            assertEquals(0, cohort.leases(imageV2));

            assertEquals(1L, nextOutput(ref), "the old turn finished on v1");
            await("retry commits", () -> {
                cohort.reconcile();
                return cohort.converged();
            });
            assertEquals("", cohort.member(key).lastFailure());
            ref.send(1L);
            assertEquals(3L, nextOutput(ref), "v2 on v1's state: 1 + 1 + 1");
        }
    }
}
