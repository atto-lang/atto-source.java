package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoActorCohortGuestTest.Host;
import dev.oreslang.runtime.AttoActorCohortV1.CanaryPhase;
import dev.oreslang.runtime.AttoActorCohortV1.CanaryPolicy;
import dev.oreslang.runtime.AttoActorCohortV1.OperationId;
import dev.oreslang.runtime.AttoActorCohortV1.OperationReceipt;
import dev.oreslang.runtime.AttoActorCohortV1.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static dev.oreslang.runtime.AttoActorCohortGuestTest.assertAssignment;
import static dev.oreslang.runtime.AttoActorCohortGuestTest.await;
import static dev.oreslang.runtime.AttoActorCohortGuestTest.nextOutput;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Deployment operations whose reply may be lost, over real compiled .atto
 * actors. Mirrors atto-source.llvm tests/atto_deploy_receipts_v1_test.c.
 */
@Timeout(120)
final class AttoDeployReceiptsGuestTest {
    private static final int N = 40;

    /** N counters on v1, and v2 (counts double) linked but not staged. */
    private static final class Fleet implements AutoCloseable {
        final Host host = new Host();
        final ActorRuntime.ActorCodeExecutor v1 = host.link("counter-v1.atto", AttoActorCohortGuestTest.V1);
        final ActorRuntime.ActorCodeExecutor v2 = host.link("counter-v2.atto", AttoActorCohortGuestTest.V2);
        final AttoActorCohortV1 cohort = host.open(v1);
        final List<Long> keys = new ArrayList<>();

        Fleet() throws Exception {
            for (long key = 0; key < N; key++) {
                keys.add(key);
                host.add(cohort, key);
            }
        }

        long epoch() { return cohort.routingEpoch(); }

        OperationReceipt submit(OperationId id, Request request) {
            OperationReceipt receipt = cohort.submit(id, request);
            if (receipt.operation() != null) assertEquals(id, receipt.operation());
            return receipt;
        }

        /** Under a new ID. */
        int submit(Request request) {
            OperationReceipt receipt = submit(cohort.issueOperation(), request);
            assertNotNull(receipt.operation(), "a new ID always leaves a receipt");
            assertFalse(receipt.replayed());
            return receipt.status();
        }

        Request traffic(long bps) { return new Request.SetTraffic(bps, epoch()); }

        void stage() { assertEquals(OK, submit(new Request.Stage(v2, epoch()))); }

        /** Members really running v2, after checking that they are exactly the routed ones. */
        int onCandidate(long bps) throws Exception { return assertAssignment(host, cohort, keys, bps, v1, v2); }

        @Override public void close() throws Exception { host.close(); }
    }

    private static void assertNoReceipt(int status, OperationReceipt receipt) {
        assertEquals(new OperationReceipt(null, status, 0, 0, 0, 0, false), receipt);
    }

    /** The reply to "10%" is lost and an operator rolls back meanwhile: the late retry must not route again. */
    @Test
    void lateRetryReturnsTheFirstReceiptAndRoutesNobody() throws Exception {
        try (Fleet f = new Fleet()) {
            f.stage();
            OperationId id = f.cohort.issueOperation();
            long epoch = f.epoch();
            assertNoReceipt(OUTCOME_UNKNOWN, f.cohort.operationStatus(id));
            OperationReceipt first = f.submit(id, new Request.SetTraffic(1000, epoch));
            int on = f.onCandidate(1000);
            assertTrue(on > 0 && on < N, "10% of the keys: " + on);
            assertEquals(new OperationReceipt(id, OK, epoch + 1, 1000, N, on, false), first);

            assertEquals(OK, f.submit(f.traffic(0)));
            assertEquals(0, f.onCandidate(0));
            long before = f.epoch();
            OperationReceipt replay = new OperationReceipt(id, OK, epoch + 1, 1000, N, on, true);
            assertEquals(replay, f.submit(id, new Request.SetTraffic(1000, epoch)));
            assertEquals(replay, f.cohort.operationStatus(id));

            // The same ID for any other request is refused, and the receipt stays.
            for (Request other : List.of(new Request.SetTraffic(10_000, epoch), new Request.SetTraffic(1000, before),
                    new Request.Abort(epoch), new Request.Promote(epoch), new Request.CancelCanary(),
                    new Request.Stage(f.v2, epoch)))
                assertNoReceipt(OPERATION_CONFLICT, f.cohort.submit(id, other));
            assertEquals(replay, f.cohort.operationStatus(id));
            assertEquals(before, f.epoch());
            assertEquals(0, f.onCandidate(0));

            // What the actors compute agrees: all of them still count once.
            for (long key : f.keys) {
                assertEquals(OK, f.cohort.send(key, 5L));
                assertEquals(5, nextOutput(f.cohort.member(key).ref()));
            }
        }
    }

    @Test
    void aRefusalIsReplayedEvenAfterItsCauseIsGone() throws Exception {
        try (Fleet f = new Fleet()) {
            f.stage();
            Request early = new Request.SetTraffic(5000, f.epoch() + 1);
            OperationId id = f.cohort.issueOperation();
            OperationReceipt refused = f.submit(id, early);
            assertEquals(STALE_EPOCH, refused.status());
            assertFalse(refused.replayed());
            assertEquals(OK, f.submit(f.traffic(0))); // now the epoch matches
            OperationReceipt again = f.submit(id, early);
            assertEquals(STALE_EPOCH, again.status());
            assertTrue(again.replayed());
            assertEquals(0, f.onCandidate(0));
            assertEquals(OK, f.submit(early), "a new ID runs it");
            assertTrue(f.onCandidate(5000) > 0);
            assertEquals(INVALID_ARGUMENT, f.submit(f.traffic(10_001)));
            assertEquals(BUSY, f.submit(new Request.Stage(f.v2, f.epoch())));
        }
    }

    @Test
    void wrongIdsRunNothing() throws Exception {
        try (Fleet f = new Fleet()) {
            f.stage();
            long before = f.epoch();
            OperationId id = f.cohort.issueOperation();
            for (long never : new long[] {0, -1, Long.MIN_VALUE, id.sequence() + 1, Long.MAX_VALUE}) {
                OperationId bad = new OperationId(id.namespace(), never);
                assertNoReceipt(INVALID_ARGUMENT, f.cohort.submit(bad, f.traffic(1000)));
                assertNoReceipt(INVALID_ARGUMENT, f.cohort.operationStatus(bad));
            }
            OperationId foreign = new OperationId(id.namespace() ^ 1, id.sequence());
            assertNoReceipt(OUTCOME_UNKNOWN, f.cohort.submit(foreign, f.traffic(1000)));
            assertNoReceipt(OUTCOME_UNKNOWN, f.cohort.operationStatus(foreign));
            assertNoReceipt(OUTCOME_UNKNOWN, f.host.open(f.v1).submit(id, f.traffic(1000)));

            // None of those used the ID up. A later ID running first does.
            assertEquals(OK, f.submit(f.traffic(0)));
            assertNoReceipt(RECEIPT_EXPIRED, f.cohort.submit(id, f.traffic(1000)));
            assertNoReceipt(RECEIPT_EXPIRED, f.cohort.operationStatus(id));
            assertEquals(before + 1, f.epoch());
            assertEquals(0, f.onCandidate(0));
        }
    }

    @Test
    void anEvictedReceiptNeverLetsItsOperationRunAgain() throws Exception {
        try (Fleet f = new Fleet()) {
            f.stage();
            OperationId id = f.cohort.issueOperation();
            Request ten = f.traffic(1000);
            assertEquals(OK, f.submit(id, ten).status());
            for (int i = 1; i < AttoActorCohortV1.RECEIPT_CAPACITY; i++) assertEquals(OK, f.submit(f.traffic(0)));
            assertTrue(f.submit(id, ten).replayed(), "still kept");
            assertEquals(OK, f.submit(f.traffic(0))); // takes its place
            assertNoReceipt(RECEIPT_EXPIRED, f.cohort.submit(id, ten));
            assertNoReceipt(RECEIPT_EXPIRED, f.cohort.operationStatus(id));
            assertEquals(0, f.onCandidate(0));
        }
    }

    @Test
    void concurrentSubmissionsOfOneIdRunItOnce() throws Exception {
        final int racers = 8;
        try (Fleet f = new Fleet(); var pool = Executors.newFixedThreadPool(racers)) {
            f.stage();
            CyclicBarrier start = new CyclicBarrier(racers);
            for (int round = 0; round < 50; round++) {
                long before = f.epoch();
                OperationId id = f.cohort.issueOperation();
                Request request = f.traffic(round % 2 == 0 ? 5000 : 0);
                List<Future<OperationReceipt>> replies = new ArrayList<>();
                for (int i = 0; i < racers; i++) replies.add(pool.submit(() -> {
                    start.await();
                    return f.cohort.submit(id, request);
                }));
                int ran = 0;
                for (var reply : replies) {
                    assertEquals(OK, reply.get().status());
                    assertEquals(before + 1, reply.get().routingEpoch());
                    if (!reply.get().replayed()) ran++;
                }
                assertEquals(1, ran);
                assertEquals(before + 1, f.epoch());
            }
            assertEquals(0, f.onCandidate(0));
        }
    }

    @Test
    void aRetriedRolloutStartOrPromotionHappensOnce() throws Exception {
        try (Fleet f = new Fleet()) {
            f.stage();
            CanaryPolicy policy = new CanaryPolicy(List.of(1000, 10_000), 1, 5, 0, null);
            Request start = new Request.StartCanary(policy, 1, f.epoch());
            OperationId id = f.cohort.issueOperation();
            OperationReceipt started = f.submit(id, start);
            assertEquals(OK, started.status());
            assertEquals(1000, started.candidateBps());
            assertTrue(started.onCandidate() > 0);
            assertEquals(started.onCandidate(), f.onCandidate(1000));

            // The controller owns routing now.
            assertEquals(BUSY, f.submit(f.traffic(0)));
            assertEquals(BUSY, f.submit(new Request.Stage(f.v2, f.epoch())));
            assertEquals(BUSY, f.submit(new Request.Promote(f.epoch())));
            assertEquals(BUSY, f.submit(new Request.Abort(f.epoch())));
            assertEquals(OK, f.submit(new Request.CancelCanary()));
            await("rolled back", () -> f.cohort.tickCanary(1).phase() == CanaryPhase.ROLLED_BACK);
            assertEquals(NO_CANDIDATE, f.submit(new Request.CancelCanary()));

            // An equal request built again is the same request. It starts nothing.
            Request rebuilt = new Request.StartCanary(
                    new CanaryPolicy(List.of(1000, 10_000), 1, 5, 0, null), 1, started.routingEpoch() - 1);
            assertTrue(f.submit(id, rebuilt).replayed());
            assertEquals(CanaryPhase.ROLLED_BACK, f.cohort.tickCanary(2).phase());
            assertNoReceipt(OPERATION_CONFLICT, f.cohort.submit(id, new Request.StartCanary(
                    new CanaryPolicy(List.of(1000, 10_000), 2, 5, 0, null), 1, started.routingEpoch() - 1)));
            assertEquals(INVALID_ARGUMENT, f.submit(new Request.StartCanary(
                    new CanaryPolicy(List.of(1000), 1, 5, 0, null), 1, f.epoch())));

            // The rollback dropped the candidate. Stage it again and promote it once.
            assertEquals(STALE_EPOCH, f.submit(new Request.Stage(f.v2, f.epoch() + 1)));
            f.stage();
            assertEquals(OK, f.submit(f.traffic(10_000)));
            assertEquals(N, f.onCandidate(10_000));
            OperationId done = f.cohort.issueOperation();
            Request promote = new Request.Promote(f.epoch());
            OperationReceipt promoted = f.submit(done, promote);
            assertEquals(OK, promoted.status());
            assertEquals(0, promoted.onCandidate());
            long stable = f.cohort.stableImage();
            assertTrue(f.submit(done, promote).replayed());
            assertEquals(stable, f.cohort.stableImage());
            assertEquals(NO_CANDIDATE, f.submit(new Request.Abort(f.epoch())));
        }
    }

    /** An operation that throws may have done something, so its ID must not run again. */
    @Test
    void anOperationThatThrowsUsesItsIdUp() throws Exception {
        try (Fleet f = new Fleet()) {
            var broken = new AttoDelegatingActorExecutorV1(f.v2) {
                @Override public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String type) {
                    throw new AssertionError("broken image");
                }
            };
            OperationId id = f.cohort.issueOperation();
            Request stage = new Request.Stage(broken, f.epoch());
            assertThrows(AssertionError.class, () -> f.cohort.submit(id, stage));
            assertNoReceipt(RECEIPT_EXPIRED, f.cohort.submit(id, stage));
            f.stage();
        }
    }

    @Test
    void aReceiptDoesNotKeepARetiredImageAlive() throws Exception {
        try (Fleet f = new Fleet()) {
            OperationId id = f.cohort.issueOperation();
            long epoch = f.epoch();
            var code = new WeakReference<>(stageAndRetire(f, id, epoch));
            await("retired code collected", () -> {
                System.gc();
                return code.get() == null;
            });
            assertTrue(f.cohort.operationStatus(id).replayed(), "the receipt itself stays");
            assertNoReceipt(OPERATION_CONFLICT, f.cohort.submit(id, new Request.Stage(f.v2, epoch)));
        }
    }

    private static ActorRuntime.ActorCodeExecutor stageAndRetire(Fleet f, OperationId id, long epoch) {
        var code = new AttoDelegatingActorExecutorV1(f.v2) { };
        Request stage = new Request.Stage(code, epoch);
        assertEquals(OK, f.submit(id, stage).status());
        assertTrue(f.submit(id, stage).replayed());
        long image = f.cohort.candidateImage();
        assertEquals(OK, f.submit(new Request.Abort(f.epoch())));
        assertEquals(OK, f.cohort.retireImage(image));
        return code;
    }
}
