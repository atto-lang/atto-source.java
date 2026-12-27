package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Real PostgreSQL coverage for atomic inbox/wake admission and leased wake
 * reconciliation. This tests the host persistence adapter only; it does not
 * claim ActorRuntime scheduler or provider integration.
 */
public final class PostgresActivationWakeSmoke {
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void rejects(Runnable work, String message) {
        try {
            work.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected rejection: " + message);
    }

    private static void expireClaim(PGSimpleDataSource ds, DurableActorStore.Address key)
            throws Exception {
        try (Connection c = ds.getConnection();
             var p = c.prepareStatement(
                 "UPDATE ores_durable_actor SET activation_wake_claim_until=" +
                 "clock_timestamp()-interval '1 second' WHERE tenant_id=? AND workflow_id=?" +
                 " AND run_id=? AND node_id=?")) {
            p.setString(1, key.tenantId());
            p.setString(2, key.workflowId());
            p.setString(3, key.runId());
            p.setString(4, key.nodeId());
            check(p.executeUpdate() == 1, "wake claim expiry fixture");
        }
    }

    public static void main(String[] args) throws Exception {
        String jdbc = System.getenv("ORES_TEST_PG_JDBC_URL");
        String user = System.getenv("ORES_TEST_PG_USER");
        String pass = System.getenv("ORES_TEST_PG_PASSWORD");
        String schema = System.getenv("ORES_TEST_PG_SCHEMA");
        if (jdbc == null || user == null || pass == null || schema == null) {
            throw new IllegalStateException("isolated PostgreSQL test environment required");
        }
        var ds = new PGSimpleDataSource();
        ds.setURL(jdbc);
        ds.setUser(user);
        ds.setPassword(pass);
        try (Connection c = ds.getConnection();
             var statement = c.createStatement()) {
            statement.execute(java.nio.file.Files.readString(
                    java.nio.file.Path.of(schema), StandardCharsets.UTF_8));
        }

        var store = new PostgresDurableActorStore(ds);
        var address = new DurableActorStore.Address("tenant-wake", "workflow", "revision", "actor");
        var initial = new DurableActorStore.Snapshot(0, 1, "code-v1", 0, bytes("zero"));
        check(store.initialize(address, initial), "initialize wake actor");
        rejects(() -> store.claimActivationWakes(0), "zero claim batch");
        rejects(() -> store.claimActivationWakes(DurableActorStore.MAX_WAKE_CLAIM_BATCH + 1),
                "oversized claim batch");
        check(store.claimActivationWakes(4).isEmpty(), "no wake before first enqueue");

        var first = new DurableActorStore.Inbound("delivery-1", bytes("first"));
        var second = new DurableActorStore.Inbound("delivery-2", bytes("second"));
        check(store.enqueue(address, first), "first message and wake obligation commit");
        var claim1 = store.claimActivationWakes(4);
        check(claim1.size() == 1 && claim1.get(0).revision() == 1, "first wake revision claimed");
        check(store.claimActivationWakes(4).isEmpty(), "live claim is not double-issued");
        check(!store.enqueue(address, first), "duplicate delivery is idempotent");
        check(store.enqueue(address, second), "new delivery while wake claim is in flight");
        check(store.acknowledgeActivationWake(claim1.get(0)), "provider acceptance settles exact revision");
        check(!store.acknowledgeActivationWake(claim1.get(0)), "duplicate wake ack is inert");

        // The second enqueue happened after claim1. Acknowledging revision 1
        // must leave revision 2 claimable; an old claim must not clear it.
        var claim2 = store.claimActivationWakes(1);
        check(claim2.size() == 1 && claim2.get(0).revision() == 2, "newer enqueue remains pending");
        check(store.releaseActivationWake(claim2.get(0)), "known failed dispatch releases exact claim");
        var claim3 = store.claimActivationWakes(1);
        check(claim3.size() == 1 && claim3.get(0).revision() == 2, "released revision retried");
        check(!claim3.get(0).token().equals(claim2.get(0).token()), "retry receives fresh capability");
        check(!store.acknowledgeActivationWake(claim2.get(0)), "old token cannot settle replacement");
        check(!store.releaseActivationWake(claim2.get(0)), "old token cannot release replacement");
        check(store.acknowledgeActivationWake(claim3.get(0)), "replacement claim acknowledged");
        check(store.claimActivationWakes(1).isEmpty(), "all accepted wake revisions settled");

        // An expired worker claim is retried with a new token; a late response
        // from the previous worker cannot erase the replacement.
        check(store.enqueue(address,
                new DurableActorStore.Inbound("delivery-3", bytes("third"))), "third enqueue");
        var expired = store.claimActivationWakes(1).get(0);
        check(expired.revision() == 3, "third activation revision");
        expireClaim(ds, address);
        var replacement = store.claimActivationWakes(1).get(0);
        check(replacement.revision() == 3 &&
              !replacement.token().equals(expired.token()), "expired claim replaced");
        check(!store.acknowledgeActivationWake(expired), "late expired claim ack denied");
        check(store.acknowledgeActivationWake(replacement), "current claim ack accepted");

        // A partial batch which hibernates with unread durable mail must
        // re-arm a new wake revision even if the previous provider wake was acked.
        var hibernateKey = new DurableActorStore.Address(
                "tenant-wake", "workflow", "hibernate", "actor");
        check(store.initialize(hibernateKey, initial), "initialize hibernate actor");
        check(store.enqueue(hibernateKey,
                new DurableActorStore.Inbound("hibernate-1", bytes("one"))), "hibernate enqueue one");
        check(store.enqueue(hibernateKey,
                new DurableActorStore.Inbound("hibernate-2", bytes("two"))), "hibernate enqueue two");
        var hibernateWake = store.claimActivationWakes(4).stream()
                .filter(w -> w.address().equals(hibernateKey)).findFirst().orElseThrow();
        check(hibernateWake.revision() == 2, "two enqueues coalesce into latest wake revision");
        check(store.acknowledgeActivationWake(hibernateWake), "provider accepted batch wake");
        var active = store.activate(hibernateKey);
        check(active.inbox().size() == 2, "wake acknowledgement did not consume inbox messages");
        var afterOne = new DurableActorStore.Snapshot(
                0, 1, "code-v1", 1, bytes("after-one"));
        check(store.commitTurn(new DurableActorStore.Turn(
                hibernateKey, active.epoch(), 0, "hibernate-1", afterOne, List.of())) == 1,
                "commit one item from the batch");
        store.hibernate(hibernateKey, active.epoch());
        var rearmed = store.claimActivationWakes(4).stream()
                .filter(w -> w.address().equals(hibernateKey)).findFirst().orElseThrow();
        check(rearmed.revision() == 3, "hibernate with unread inbox re-arms wake revision");
        check(store.acknowledgeActivationWake(rearmed), "second activation accepted");
        var activeAgain = store.activate(hibernateKey);
        check(activeAgain.epoch() == 2 && activeAgain.inbox().size() == 1,
                "second activation resumes remaining inbox");
        var afterTwo = new DurableActorStore.Snapshot(
                0, 1, "code-v1", 2, bytes("after-two"));
        check(store.commitTurn(new DurableActorStore.Turn(
                hibernateKey, activeAgain.epoch(), 1, "hibernate-2", afterTwo, List.of())) == 2,
                "commit final inbox item");
        store.hibernate(hibernateKey, activeAgain.epoch());
        check(store.claimActivationWakes(4).stream()
                .noneMatch(w -> w.address().equals(hibernateKey)),
                "empty inbox does not create another wake obligation");

        // A wake delivered while the actor is already active is routed to
        // the current placement, which can pull new inbox rows under its epoch.
        var activeKey = new DurableActorStore.Address(
                "tenant-wake", "workflow", "active", "actor");
        check(store.initialize(activeKey, initial), "initialize active actor");
        check(store.enqueue(activeKey,
                new DurableActorStore.Inbound("active-1", bytes("one"))), "active enqueue one");
        var activeWake1 = store.claimActivationWakes(8).stream()
                .filter(w -> w.address().equals(activeKey)).findFirst().orElseThrow();
        check(store.acknowledgeActivationWake(activeWake1), "first active wake accepted");
        var activePlacement = store.activate(activeKey);
        check(activePlacement.inbox().size() == 1, "initial activation inbox snapshot");
        var activeAfterOne = new DurableActorStore.Snapshot(
                0, 1, "code-v1", 1, bytes("active-one"));
        check(store.commitTurn(new DurableActorStore.Turn(
                activeKey, activePlacement.epoch(), 0, "active-1",
                activeAfterOne, List.of())) == 1, "active actor commits first message");

        check(store.enqueue(activeKey,
                new DurableActorStore.Inbound("active-2", bytes("two"))),
                "enqueue while actor placement remains active");
        var activeWake2 = store.claimActivationWakes(8).stream()
                .filter(w -> w.address().equals(activeKey)).findFirst().orElseThrow();
        check(activeWake2.revision() == 2, "enqueue while active advances wake revision");
        check(store.acknowledgeActivationWake(activeWake2), "active-placement wake accepted");
        var pulled = store.pullPending(activeKey, activePlacement.epoch(), 8);
        check(pulled.size() == 1 && pulled.get(0).deliveryId().equals("active-2"),
                "active placement pulls newly arrived message");
        check(store.pullPending(activeKey, activePlacement.epoch(), 8).equals(pulled),
                "pull is non-consuming until commit");
        var activeAfterTwo = new DurableActorStore.Snapshot(
                0, 1, "code-v1", 2, bytes("active-two"));
        check(store.commitTurn(new DurableActorStore.Turn(
                activeKey, activePlacement.epoch(), 1, "active-2",
                activeAfterTwo, List.of())) == 2, "active placement commits pulled message");
        check(store.pullPending(activeKey, activePlacement.epoch(), 8).isEmpty(),
                "committed inbox is no longer pullable");
        store.hibernate(activeKey, activePlacement.epoch());
        try {
            store.pullPending(activeKey, activePlacement.epoch(), 8);
            throw new AssertionError("hibernated activation must not pull");
        } catch (PostgresDurableActorStore.StaleActivationException expected) {
            // A stale placement cannot continue reading after hibernation.
        }
        check(store.claimActivationWakes(8).stream()
                .noneMatch(w -> w.address().equals(activeKey)),
                "hibernating with an empty inbox does not generate another wake");

        // FIFO is enforced at commit, not only by the order in which
        // pullPending happens to return rows.
        var fifoKey = new DurableActorStore.Address(
                "tenant-wake", "workflow", "fifo", "actor");
        check(store.initialize(fifoKey, initial), "initialize FIFO actor");
        check(store.enqueue(fifoKey,
                new DurableActorStore.Inbound("fifo-1", bytes("one"))), "enqueue FIFO first");
        check(store.enqueue(fifoKey,
                new DurableActorStore.Inbound("fifo-2", bytes("two"))), "enqueue FIFO second");
        var fifoWake = store.claimActivationWakes(8).stream()
                .filter(w -> w.address().equals(fifoKey)).findFirst().orElseThrow();
        check(store.acknowledgeActivationWake(fifoWake), "FIFO activation wake accepted");
        var fifoActivation = store.activate(fifoKey);
        var fifoSecondSnapshot = new DurableActorStore.Snapshot(
                0, 1, "code-v1", 1, bytes("must-not-commit"));
        try {
            store.commitTurn(new DurableActorStore.Turn(
                    fifoKey, fifoActivation.epoch(), 0, "fifo-2",
                    fifoSecondSnapshot, List.of()));
            throw new AssertionError("out-of-order durable commit must be rejected");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("FIFO"), "FIFO rejection diagnostic");
        }
        var fifoRemaining = store.pullPending(fifoKey, fifoActivation.epoch(), 8);
        check(fifoRemaining.size() == 2 &&
                fifoRemaining.get(0).deliveryId().equals("fifo-1") &&
                fifoRemaining.get(1).deliveryId().equals("fifo-2"),
                "out-of-order commit did not consume either delivery");
        var fifoOne = new DurableActorStore.Snapshot(0, 1, "code-v1", 1, bytes("one"));
        check(store.commitTurn(new DurableActorStore.Turn(
                fifoKey, fifoActivation.epoch(), 0, "fifo-1", fifoOne, List.of())) == 1,
                "oldest durable delivery commits first");
        var fifoTwo = new DurableActorStore.Snapshot(0, 1, "code-v1", 2, bytes("two"));
        check(store.commitTurn(new DurableActorStore.Turn(
                fifoKey, fifoActivation.epoch(), 1, "fifo-2", fifoTwo, List.of())) == 2,
                "second durable delivery commits next");
        store.hibernate(fifoKey, fifoActivation.epoch());
        check(store.claimActivationWakes(8).stream()
                .noneMatch(w -> w.address().equals(fifoKey)),
                "FIFO actor drained without residual wake");

        // Concurrent scanners may claim different actors, but only one can
        // claim the same actor/revision at a time (SKIP LOCKED + row fencing).
        var racing = new DurableActorStore.Address("tenant-wake", "workflow", "race", "actor");
        check(store.initialize(racing, initial), "initialize race actor");
        check(store.enqueue(racing,
                new DurableActorStore.Inbound("race-delivery", bytes("race"))), "race enqueue");
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(8);
        var wins = new AtomicInteger();
        var winningClaim = new AtomicReference<DurableActorStore.WakeClaim>();
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        try {
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    var claimed = store.claimActivationWakes(1);
                    if (!claimed.isEmpty()) {
                        wins.incrementAndGet();
                        winningClaim.set(claimed.get(0));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        check(wins.get() == 1 && winningClaim.get() != null,
                "one current claimant per actor/revision");
        check(store.acknowledgeActivationWake(winningClaim.get()), "winning scanner settles claim");
        var finalClaim = store.claimActivationWakes(1);
        check(finalClaim.isEmpty(), "claim fully settled after sole winner");
        System.out.println("POSTGRES_DURABLE_ACTIVATION_WAKE_PASS|guest_runtime=NOT_TESTED");
    }
}
