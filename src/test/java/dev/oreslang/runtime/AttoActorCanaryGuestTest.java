package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoActorCohortGuestTest.Host;
import dev.oreslang.runtime.AttoActorCohortV1.CanaryPhase;
import dev.oreslang.runtime.AttoActorCohortV1.CanaryPolicy;
import dev.oreslang.runtime.AttoActorCohortV1.CanaryReport;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static dev.oreslang.runtime.AttoActorCohortGuestTest.SALT;
import static dev.oreslang.runtime.AttoActorCohortGuestTest.assertAssignment;
import static dev.oreslang.runtime.AttoActorCohortGuestTest.await;
import static dev.oreslang.runtime.AttoActorCohortGuestTest.nextOutput;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The automatic canary controller over real compiled .atto actors. Rules:
 * atto-common-source contracts/v1/hot-deploy "Automatic canary control".
 * Time is a counter owned by the test, as it is by a host.
 */
@Timeout(120)
final class AttoActorCanaryGuestTest {
    /**
     * State is reached only through handle_state, as atto-platform-conformance
     * actors/fail/189 requires. {@code before} runs first; {@code reply} sees
     * the new count as {@code total}.
     */
    private static String counter(String moreState, String before, String added, String reply) {
        return """
                define actor Counter as
                  state {
                    let int count: 0
                %s
                  }

                  receive(ActorMail<int> mail): void {
                %s
                    self.handle_state(critical-write |s| -> { s.count = s.count + %s; });
                    val total = self.handle_state(critical-read |s| -> s.count);
                    self.send(%s);
                    return;
                  }
                end

                pub routine main(): void {
                  return;
                }
                """.formatted(moreState, before, added, reply);
    }

    /** Announces the turn with 0, then is busy for mail.value iterations. */
    private static final String BUSY_LOOP = """
                    self.send(0);
                    let int i = mail.value;
                    loop {
                      if i <= 0 then break; fi
                      set i <- i - 1;
                    }
            """;
    private static final String V1 = counter("", "", "mail.value", "total");
    /** Counts double. */
    private static final String V2 = counter("", "", "mail.value + mail.value", "total");
    private static final String V2_CRASHES_ON_7 =
            counter("", "", "mail.value + mail.value", "total + Integer.div_trunc(0, mail.value - 7)");
    private static final String V3_UNHEALTHY = counter("", "", "mail.value", "0 - total");
    private static final String V4_NEW_FIELD = counter("    let int bonus: 1000", "", "mail.value",
            "total + self.handle_state(critical-read |s| -> s.bonus)");
    private static final String V1_SLOW = counter("", BUSY_LOOP, "1", "total");
    private static final String V1_SLOW_CRASH = counter("", BUSY_LOOP, "1", "Integer.div_trunc(total, i)");

    private static CanaryPolicy policy(long minSamples, long maxTicks, long maxFailures,
                                       Predicate<AttoActorCohortV1.Member> healthy, Integer... steps) {
        return new CanaryPolicy(List.of(steps), minSamples, maxTicks, maxFailures, healthy);
    }

    /** Keys with a bucket in [from, to). */
    private static List<Long> keysIn(int from, int to, int count) {
        List<Long> keys = new ArrayList<>();
        for (long key = 1; keys.size() < count; key++) {
            int bucket = AttoDeployRouteV1.bucket(SALT, key);
            if (bucket >= from && bucket < to) keys.add(key);
        }
        return keys;
    }

    private static CanaryReport tickUntil(AttoActorCohortV1 cohort, long now, CanaryPhase phase) throws Exception {
        CanaryReport[] last = new CanaryReport[1];
        await("canary " + phase, () -> (last[0] = cohort.tickCanary(now)).phase() == phase);
        return last[0];
    }

    private static CanaryReport tickUntilSamples(AttoActorCohortV1 cohort, long now, long samples) throws Exception {
        CanaryReport[] last = new CanaryReport[1];
        await(samples + " samples", () -> (last[0] = cohort.tickCanary(now)).samples() >= samples);
        return last[0];
    }

    @Test
    void healthyCandidateIsRolledOutStepByStepAndPromoted() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> keys = new ArrayList<>(keysIn(0, 1000, 3));
            keys.addAll(keysIn(1000, 5000, 4));
            keys.addAll(keysIn(5000, 10_000, 5));
            Map<Long, Long> total = new HashMap<>();
            for (long key : keys) {
                host.add(cohort, key);
                total.put(key, 0L);
            }
            long old = cohort.stableImage();
            assertEquals(OK, cohort.stage(v2));
            // 50 bps has no member here: a step that exposes nobody is passed over.
            CanaryReport report = cohort.startCanary(policy(6, 5, 0, null, 1, 1000, 5000, 10_000), 0, 1);
            assertEquals(OK, report.status());
            assertEquals(CanaryPhase.RUNNING, report.phase());
            assertEquals(0, report.onCandidate());
            report = cohort.tickCanary(1);
            assertEquals(1, report.step(), "passed over");

            int[] members = {0, 3, 7, 12};
            int[] bps = {1, 1000, 5000, 10_000};
            long now = 1;
            for (int step = 1; step <= 3; step++) {
                assertEquals(members[step], report.onCandidate());
                assertEquals(members[step], assertAssignment(host, cohort, keys, bps[step], v1, v2));
                assertEquals(OK, cohort.tickCanary(now).status());
                assertEquals(step, cohort.tickCanary(now).step(), "no evidence yet: hold");
                int finished = 0;
                while (finished < 6) {
                    for (long key : keys) {
                        assertEquals(OK, cohort.send(key, 1L));
                        boolean on = AttoDeployRouteV1.bucket(SALT, key) < bps[step];
                        assertEquals(total.merge(key, on ? 2L : 1L, Long::sum),
                                nextOutput(cohort.member(key).ref()), "key " + key + " at step " + step);
                    }
                    finished += members[step];
                }
                now++;
                // The report's samples are the step's evidence, or 0 once the next step began.
                int expected = step;
                report = cohort.tickCanary(now);
                long at = now;
                CanaryReport[] last = {report};
                await("step " + step + " passed", () -> last[0].step() > expected
                        || last[0].phase() == CanaryPhase.PROMOTED || (last[0] = cohort.tickCanary(at)) == null);
                report = last[0];
                assertEquals(0, report.failures());
            }
            assertEquals(CanaryPhase.PROMOTED, report.phase());
            assertEquals(0, cohort.candidateImage());
            assertEquals(OK, cohort.retireImage(old), "nothing runs v1 any more");
            assertEquals(CanaryPhase.PROMOTED, cohort.tickCanary(now).phase(), "ticking on is harmless");
            assertEquals(OK, cohort.stage(v1), "the next rollout can begin");
            assertEquals(NO_CANDIDATE, cohort.tickCanary(now).status(), "a new candidate has no history");
        }
    }

    /** One canary crashes; the healthy one beside it must go back too, with what it wrote. */
    @Test
    void crashFencesTheCandidateAndRollsEveryCanaryBack() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var bad = host.link("counter-bad.atto", V2_CRASHES_ON_7);
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> canaries = keysIn(0, 5000, 2);
            long failing = canaries.get(0), healthy = canaries.get(1), stable = keysIn(5000, 10_000, 1).get(0);
            for (long key : List.of(failing, healthy, stable)) host.add(cohort, key);
            var failingRef = cohort.member(failing).ref();
            assertEquals(OK, cohort.stage(bad));
            long image = cohort.candidateImage();
            assertEquals(OK, cohort.startCanary(policy(100, 100, 0, null, 5000, 10_000), 0, 1).status());
            await("adopted", cohort::converged);
            assertEquals(OK, cohort.send(healthy, 5L));
            assertEquals(10L, nextOutput(cohort.member(healthy).ref()));

            assertEquals(OK, cohort.send(failing, 7L));
            assertTrue(failingRef.awaitTermination(30, TimeUnit.SECONDS));
            // Fenced by the crash itself, before any tick.
            await("fenced", () -> cohort.send(healthy, 1L) == NO_ELIGIBLE_ROUTE);
            assertEquals(NO_ELIGIBLE_ROUTE, cohort.send(failing, 1L));
            assertEquals(OK, cohort.send(stable, 3L), "stable members keep serving");
            assertEquals(3L, nextOutput(cohort.member(stable).ref()));

            CanaryReport report = cohort.tickCanary(1);
            assertEquals(OK, report.status());
            assertEquals(1, report.failures());
            assertTrue(report.fenced());
            assertEquals(0, report.candidateBps(), "routed back at once");
            report = tickUntil(cohort, 2, CanaryPhase.ROLLED_BACK);
            assertEquals(0, cohort.candidateImage());
            assertEquals(0, cohort.leases(image));
            assertSame(v1.codeImage(), host.actors.codeImageFor(cohort.member(healthy).ref()).orElseThrow());

            var again = cohort.restartMember(failing, failingRef);
            assertEquals(cohort.stableImage(), again.image());
            host.spawned.add(again.replacement());
            assertEquals(OK, cohort.send(failing, 7L));
            assertEquals(7L, nextOutput(again.replacement()), "restarted on v1, fresh state");
            // Messages accepted while probing for the fence also ran; the reply counts on from them.
            assertEquals(OK, cohort.send(healthy, 0L));
            long value = nextOutput(cohort.member(healthy).ref());
            assertTrue(value >= 10, "writes of the bad version are kept: " + value);
        }
    }

    @Test
    void missedDeadlineRollsBack() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            long key = keysIn(0, 5000, 1).get(0);
            host.add(cohort, key);
            assertEquals(OK, cohort.stage(v2));
            assertEquals(OK, cohort.startCanary(policy(2, 10, 0, null, 5000, 10_000), 100, 1).status());
            await("adopted", cohort::converged);
            assertEquals(OK, cohort.send(key, 1L));
            assertEquals(2L, nextOutput(cohort.member(key).ref()));
            assertEquals(1, tickUntilSamples(cohort, 109, 1).samples());
            assertEquals(CanaryPhase.RUNNING, cohort.tickCanary(109).phase(), "one tick left");
            assertEquals(INVALID_ARGUMENT, cohort.tickCanary(108).status(), "time went backwards");
            CanaryReport report = tickUntil(cohort, 110, CanaryPhase.ROLLED_BACK);
            assertEquals(0, report.failures(), "missing evidence, not a failure");
        }
    }

    /** Evidence belongs to the image that ran the turn, not the one routed. */
    @Test
    void turnsOfTheOldImageAreNotEvidence() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow.atto", V1_SLOW);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            var ref = host.add(cohort, 11);
            assertEquals(OK, cohort.stage(v2));
            ref.send(2_000_000L);
            assertEquals(0L, nextOutput(ref), "a v1 turn is running");
            assertEquals(OK, cohort.startCanary(policy(3, 1000, 0, null, 10_000), 0, 1).status());
            assertEquals(OK, cohort.send(11, 10L), "queued behind v1's turn");
            assertEquals(OK, cohort.send(11, 10L));
            CanaryReport during = cohort.tickCanary(1);
            assertEquals(1L, nextOutput(ref), "v1 finished its turn");
            assertEquals(21L, nextOutput(ref), "v2 ran the queued mail");
            assertEquals(41L, nextOutput(ref));
            assertEquals(0, during.samples());
            await("adopted", cohort::converged);
            assertEquals(2, tickUntilSamples(cohort, 2, 2).samples(), "v2's two turns, not v1's one");
            assertEquals(CanaryPhase.RUNNING, cohort.tickCanary(3).phase());
            assertEquals(OK, cohort.send(11, 1L));
            assertEquals(43L, nextOutput(ref));
            tickUntil(cohort, 4, CanaryPhase.PROMOTED);
        }
    }

    @Test
    void crashOnTheOldImageIsNotTheCandidatesButARestartIs() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow-crash.atto", V1_SLOW_CRASH);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            var ref = host.add(cohort, 11);
            assertEquals(OK, cohort.stage(v2));
            ref.send(2_000_000L);
            assertEquals(0L, nextOutput(ref), "a v1 turn is running");
            assertEquals(OK, cohort.startCanary(policy(1, 1000, 0, null, 10_000), 0, 1).status());
            assertTrue(cohort.member(11).upgrading());
            assertTrue(ref.awaitTermination(30, TimeUnit.SECONDS));
            await("ended", () -> cohort.member(11).terminated() && !cohort.member(11).upgrading());
            CanaryReport report = cohort.tickCanary(1);
            assertEquals(CanaryPhase.RUNNING, report.phase());
            assertEquals(0, report.failures());
            var again = cohort.restartMember(11, ref);
            assertEquals(OK, again.status());
            host.spawned.add(again.replacement());
            report = cohort.tickCanary(2);
            assertEquals(1, report.failures(), "a restart during a rollout is never explained away");
            tickUntil(cohort, 3, CanaryPhase.ROLLED_BACK);
        }
    }

    /** Dead before traffic reached it: neither its crash nor the restart that replaces it is the candidate's. */
    @Test
    void deadBeforeRoutingIsNotTheCandidatesFailure() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-crash-7.atto", V2_CRASHES_ON_7);
            var v2 = host.link("counter-v2.atto", V2);
            long early = keysIn(0, 5000, 1).get(0), late = keysIn(5000, 10_000, 1).get(0);
            long other = keysIn(0, 5000, 2).get(1);
            for (boolean published : new boolean[]{true, false}) {
                AttoActorCohortV1 cohort = host.open(v1);
                for (long key : List.of(early, late, other)) host.add(cohort, key);
                var first = cohort.member(early).ref();
                var second = cohort.member(late).ref();
                assertEquals(OK, cohort.stage(v2));
                var start = policy(1, 100, 0, null, 5000, 10_000);
                if (published) {
                    first.send(7L);
                    await("crash published", () -> cohort.member(early).terminated());
                    assertEquals(OK, cohort.startCanary(start, 0, 1).status());
                } else {
                    synchronized (cohort) { // the cohort cannot hear of the crash before it routes the actor
                        first.send(7L);
                        // Deregistered, so routing it takes no actor lock, which the dying actor now holds.
                        await("crash", () -> host.actors.codeImageFor(first).isEmpty());
                        assertFalse(cohort.member(early).terminated());
                        assertEquals(OK, cohort.startCanary(start, 0, 1).status());
                    }
                }
                await("crash published", () -> cohort.member(early).terminated());
                assertEquals(0, cohort.tickCanary(1).failures(), "dead at the first step");
                assertEquals(OK, restart(host, cohort, early, first));
                CanaryReport report = cohort.tickCanary(2);
                assertEquals(CanaryPhase.RUNNING, report.phase());
                assertEquals(0, report.failures(), "nor is its restart");

                second.send(7L);
                assertTrue(second.awaitTermination(30, TimeUnit.SECONDS));
                await("crash published", () -> cohort.member(late).terminated());
                assertEquals(OK, cohort.send(other, 1L));
                assertEquals(2L, nextOutput(cohort.member(other).ref()));
                await("next step", () -> cohort.tickCanary(3).step() == 1);
                assertEquals(OK, restart(host, cohort, late, second));
                assertEquals(0, cohort.tickCanary(4).failures(), "dead at a later step");
                assertEquals(OK, cohort.send(late, 1L));
                assertEquals(2L, nextOutput(cohort.member(late).ref()), "the replacement runs the candidate");
                assertEquals(0, tickUntil(cohort, 5, CanaryPhase.PROMOTED).failures());
            }
        }
    }

    private static int restart(Host host, AttoActorCohortV1 cohort, long key, ActorRuntime.ActorRef<Object> failed)
            throws Exception {
        AttoActorCohortV1.Restart[] result = new AttoActorCohortV1.Restart[1];
        await("restart", () -> (result[0] = cohort.restartMember(key, failed)).status() != BUSY);
        if (result[0].replacement() != null) host.spawned.add(result[0].replacement());
        return result[0].status();
    }

    /** A receive that is waiting has not succeeded. */
    @Test
    void suspendedTurnCountsOnlyWhenItFinishes() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var release = new OresFuture<Void>();
            var suspended = new CountDownLatch(1);
            var waits = new AttoDelegatingActorExecutorV1(host.link("counter-v2.atto", V2)) {
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                                   ActorRuntime.ActorInboxMail<Object> mail,
                                                   ActorRuntime.ActorContext<Object> context) throws Exception {
                    super.receiveActor(type, state, mail, context);
                    context.runtime().suspendCurrentUserMailboxUntil(release);
                    suspended.countDown();
                }
            };
            AttoActorCohortV1 cohort = host.open(v1);
            host.add(cohort, 11);
            assertEquals(OK, cohort.stage(waits));
            assertEquals(OK, cohort.startCanary(policy(1, 10, 0, null, 10_000), 0, 1).status());
            assertEquals(OK, cohort.send(11, 1L));
            assertTrue(suspended.await(30, TimeUnit.SECONDS));
            assertEquals(2L, nextOutput(cohort.member(11).ref()), "it has even replied");
            await("adopted", cohort::converged);
            for (int i = 0; i < 20; i++) {
                assertEquals(0, cohort.tickCanary(1).samples());
                Thread.sleep(1);
            }
            assertEquals(CanaryPhase.RUNNING, cohort.tickCanary(1).phase());
            release.completeFromRuntime(null);
            tickUntil(cohort, 2, CanaryPhase.PROMOTED);
        }
    }

    @Test
    void refusedAdoptionIsOneFailureAndIsRetriedOnlyOnRequest() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow.atto", V1_SLOW);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1, Duration.ofMillis(20));
            long busy = keysIn(0, 1000, 1).get(0), other = keysIn(1000, 5000, 1).get(0);
            var ref = host.add(cohort, busy);
            host.add(cohort, other);
            assertEquals(OK, cohort.stage(v2));
            ref.send(3_000_000L);
            assertEquals(0L, nextOutput(ref), "a v1 turn is running");
            assertEquals(OK, cohort.startCanary(policy(1, 1000, 1, null, 1000, 5000, 10_000), 0, 1).status());
            await("refused", () -> !cohort.member(busy).upgrading());
            assertTrue(cohort.member(busy).lastFailure().contains("ROLLED_BACK_DRAIN_TIMEOUT"));
            assertEquals(1L, nextOutput(ref), "the old turn finished on v1");
            for (int i = 1; i < 5; i++) {
                CanaryReport report = cohort.tickCanary(i);
                assertEquals(1, report.failures(), "counted once, and tolerated");
                assertEquals(CanaryPhase.RUNNING, report.phase());
                assertFalse(cohort.member(busy).upgrading());
            }
            assertEquals(NO_ELIGIBLE_ROUTE, cohort.send(busy, 1L), "a member with a failure takes no new work");
            assertEquals(cohort.stableImage(), cohort.member(busy).installedImage(), "not retried by itself");
            // On a busy machine 20 ms may be too short for an idle actor too, and then only another request helps.
            await("adopted on request", () -> {
                if (!cohort.converged() && !cohort.member(busy).upgrading()) cohort.reconcile();
                return cohort.converged();
            });
            assertEquals(cohort.candidateImage(), cohort.member(busy).installedImage());
            assertEquals(CanaryPhase.ROLLING_BACK, rolling(cohort.cancelCanary()));
            tickUntil(cohort, 5, CanaryPhase.ROLLED_BACK);
        }
    }

    /** cancel may finish at once when nothing has to move. */
    private static CanaryPhase rolling(CanaryReport report) {
        assertEquals(OK, report.status());
        return report.phase();
    }

    @Test
    void failedHealthCheckRollsBack() throws Exception {
        for (boolean throwing : new boolean[]{false, true}) {
            try (Host host = new Host()) {
                var v1 = host.link("counter-v1.atto", V1);
                var v3 = host.link("counter-v3.atto", V3_UNHEALTHY);
                AttoActorCohortV1 cohort = host.open(v1);
                List<Long> keys = keysIn(0, 5000, 3);
                for (long key : keys) host.add(cohort, key);
                Map<Long, Long> replies = new ConcurrentHashMap<>();
                List<String> misuse = new ArrayList<>();
                assertEquals(OK, cohort.stage(v3));
                assertEquals(OK, cohort.startCanary(policy(100, 100, 0, member -> {
                    if (Thread.holdsLock(cohort)) misuse.add("host code ran under the cohort's lock");
                    if (!member.onCandidate()) misuse.add("asked about a stable member");
                    if (throwing) throw new IllegalStateException("no metrics");
                    return replies.getOrDefault(member.key(), 0L) >= 0;
                }, 5000, 10_000), 0, 1).status());
                await("adopted", cohort::converged);
                assertEquals(CanaryPhase.RUNNING, cohort.tickCanary(1).phase(), "nothing to judge yet");
                for (long key : keys) {
                    assertEquals(OK, cohort.send(key, 1L));
                    replies.put(key, nextOutput(cohort.member(key).ref()));
                }
                CanaryReport report = tickUntil(cohort, 2, CanaryPhase.ROLLED_BACK);
                assertTrue(report.failures() >= 1 && report.failures() <= keys.size(), "once per member at most");
                assertEquals(List.of(), misuse);
                for (long key : keys) {
                    assertEquals(OK, cohort.send(key, 1L));
                    assertEquals(2L, nextOutput(cohort.member(key).ref()), "v1 again, on the state v3 left");
                }
            }
        }
    }

    @Test
    void schemaChangeHasOneStepAndHaltsInsteadOfRollingBack() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v4 = host.link("counter-v4.atto", V4_NEW_FIELD);
            AttoActorCohortV1 cohort = host.open(v1);
            List<Long> keys = keysIn(0, 10_000, 4);
            for (long key : keys) host.add(cohort, key);
            assertEquals(OK, cohort.stage(v4));
            assertEquals(ROLLBACK_UNAVAILABLE,
                    cohort.startCanary(policy(1, 5, 0, null, 5000, 10_000), 0, 1).status(), "no partial canary");
            assertEquals(1, cohort.routingEpoch());
            assertEquals(OK, cohort.startCanary(policy(100, 5, 0, null, 10_000), 0, 1).status());
            await("migrated", cohort::converged);
            CanaryReport report = cohort.tickCanary(5); // deadline without evidence
            assertEquals(ROLLBACK_UNAVAILABLE, report.status());
            assertEquals(CanaryPhase.HALTED, report.phase());
            assertTrue(report.fenced());
            for (long key : keys) assertEquals(NO_ELIGIBLE_ROUTE, cohort.send(key, 1L));
            assertEquals(ROLLBACK_UNAVAILABLE, cohort.setTraffic(0, 2), "routing is the operator's again");
            assertEquals(OK, cohort.promote(2), "the operator accepts it");
            for (long key : keys) {
                assertEquals(OK, cohort.send(key, 1L));
                assertEquals(1001L, nextOutput(cohort.member(key).ref()));
            }
        }
    }

    /** Evidence from the members that have migrated must not make the change final for one that has not. */
    @Test
    void schemaChangeIsNotPromotedBeforeEveryMemberHasMigrated() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-slow.atto", V1_SLOW);
            var v4 = host.link("counter-v4.atto", V4_NEW_FIELD);
            AttoActorCohortV1 cohort = host.open(v1);
            var slow = host.add(cohort, 11);
            var quick = host.add(cohort, 12);
            assertEquals(OK, cohort.stage(v4));
            slow.send(3_000_000L);
            assertEquals(0L, nextOutput(slow), "a v1 turn is running");
            assertEquals(OK, cohort.startCanary(policy(1, 1000, 0, null, 10_000), 0, 1).status());
            assertEquals(OK, cohort.send(12, 1L));
            assertEquals(1001L, nextOutput(quick));
            boolean checked = false;
            while (cohort.member(11).upgrading()) {
                CanaryReport report = cohort.tickCanary(1);
                if (!cohort.member(11).upgrading()) break;
                assertEquals(CanaryPhase.RUNNING, report.phase());
                checked |= report.samples() == 1;
            }
            assertTrue(checked, "held although the sample was there");
            tickUntil(cohort, 2, CanaryPhase.PROMOTED);
            assertTrue(cohort.converged());
        }
    }

    @Test
    void controllerOwnsRoutingWhileItRuns() throws Exception {
        try (Host host = new Host()) {
            var v1 = host.link("counter-v1.atto", V1);
            var v2 = host.link("counter-v2.atto", V2);
            AttoActorCohortV1 cohort = host.open(v1);
            host.add(cohort, 11);
            var good = policy(1, 10, 0, null, 10_000);
            assertEquals(NO_CANDIDATE, cohort.startCanary(good, 0, 1).status());
            assertEquals(NO_CANDIDATE, cohort.tickCanary(0).status());
            assertEquals(NO_CANDIDATE, cohort.cancelCanary().status());
            assertEquals(BAD_MEMBER, cohort.send(99, 1L));
            assertEquals(OK, cohort.stage(v2));
            for (var bad : List.of(policy(1, 10, 0, null), policy(1, 10, 0, null, 5000),
                    policy(1, 10, 0, null, 5000, 5000, 10_000), policy(1, 10, 0, null, 0, 10_000),
                    policy(1, 10, 0, null, 10_000, 10_001), policy(0, 10, 0, null, 10_000),
                    policy(1, 0, 0, null, 10_000), policy(1, 10, -1, null, 10_000),
                    policy(1, 10, 0, null, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 10_000)))
                assertEquals(INVALID_ARGUMENT, cohort.startCanary(bad, 0, 1).status(), bad::toString);
            assertEquals(INVALID_ARGUMENT, cohort.startCanary(good, -1, 1).status());
            assertEquals(STALE_EPOCH, cohort.startCanary(good, 0, 2).status());
            assertEquals(1, cohort.routingEpoch(), "refusals change nothing");

            assertEquals(OK, cohort.setTraffic(10_000, 1));
            assertEquals(BUSY, cohort.startCanary(good, 0, 2).status(), "traffic is already on the candidate");
            assertEquals(OK, cohort.setTraffic(0, 2));
            await("back on stable", cohort::converged);

            assertEquals(OK, cohort.startCanary(good, 0, 3).status());
            assertEquals(BUSY, cohort.startCanary(good, 0, 4).status());
            assertEquals(BUSY, cohort.setTraffic(0, 4));
            assertEquals(BUSY, cohort.promote(4));
            assertEquals(BUSY, cohort.abort(4));
            assertEquals(BUSY, cohort.stage(v1));
            await("adopted", cohort::converged);
            assertEquals(CanaryPhase.ROLLING_BACK, rolling(cohort.cancelCanary()));
            assertEquals(BUSY, cohort.setTraffic(0, cohort.routingEpoch()), "still the controller's");
            tickUntil(cohort, 1, CanaryPhase.ROLLED_BACK);
            assertEquals(OK, cohort.send(11, 1L));
            assertEquals(1L, nextOutput(cohort.member(11).ref()), "v1");
        }
    }

    /** A method added to the interface must not silently bypass the wrapped code. */
    @Test
    void delegatingExecutorForwardsEveryMethod() throws Exception {
        for (var method : ActorRuntime.ActorCodeExecutor.class.getMethods())
            assertEquals(AttoDelegatingActorExecutorV1.class, AttoDelegatingActorExecutorV1.class
                    .getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass(), method.toString());
    }
}
