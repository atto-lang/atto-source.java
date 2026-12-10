package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class CohortOwnedPublicationV1Standalone {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("owned publication invariant violated");
    }
    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("invalid ownership operation admitted");
    }
    private static CohortPublicationV1.Entry retired(long gen) {
        return new CohortPublicationV1.Entry(gen, null, null, null);
    }
    private static CohortPublicationV1.Entry live(long gen) {
        return new CohortPublicationV1.Entry(gen, new Object(), new Object(), new Object());
    }
    private static CohortStagingClaimV1<CohortStagingClaimV1.Reservation> staged(long episode, CohortStagingClaimV1.Reservation token) {
        var claim = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(episode);
        claim.begin(episode);
        claim.finishReservation(token);
        return claim;
    }
    private static void verifyTraces() {
        int accepted = 0, denied = 0;
        for (int history = 0; history < 32768; ++history) {
            var registry = new CohortPublicationV1(List.of(retired(1), retired(2)));
            var before = registry.snapshot();
            long ea = 9007199254740993L, eb = 9007199254740994L;
            var va = List.of(live(3), live(4));
            var vb = List.of(live(5), live(6));
            var ta = new CohortPublicationV1.BoundReservation(ea, 0, new long[]{1, 2}, va);
            var tb = new CohortPublicationV1.BoundReservation(eb, 0, new long[]{1, 2}, vb);
            var a = staged(ea, ta);
            var b = staged(eb, tb);
            var pa = registry.prepareStaged(ea, a, ta);
            var pb = registry.prepareStaged(eb, b, tb);
            int[] phases = {2, 2};
            int winner = -1, encoded = history;
            for (int step = 0; step < 5; ++step) {
                int op = encoded & 7; encoded >>>= 3;
                boolean actual, expected = false;
                if (op < 6) {
                    int slot = op / 3, action = op % 3;
                    var claim = slot == 0 ? a : b;
                    long episode = slot == 0 ? ea : eb;
                    if (action == 0) {
                        expected = phases[slot] == 2 && winner == -1;
                        if (expected) { phases[slot] = 4; winner = slot; }
                        actual = registry.commitStaged(slot == 0 ? pa : pb, episode, claim);
                    } else if (action == 1) {
                        expected = phases[slot] == 2;
                        if (expected) phases[slot] = 3;
                        try {
                            check(claim.takeForDiscard(episode) == (slot == 0 ? ta : tb));
                            actual = true;
                        } catch (IllegalStateException rejected) { actual = false; }
                    } else {
                        expected = phases[slot] == 3;
                        if (expected) phases[slot] = 4;
                        try {
                            if (claim.phase() == CohortStagingClaimV1.Phase.DISCARDING)
                                (slot == 0 ? ta : tb).confirmCleanupReleased();
                            claim.finishDiscard(); actual = true;
                        }
                        catch (IllegalStateException rejected) { actual = false; }
                    }
                } else if (op == 6) actual = registry.commitStaged(pa, ea, b);
                else actual = registry.commitStaged(pa, eb, a);
                check(actual == expected);
                if (actual) ++accepted; else ++denied;
                check(a.phase().ordinal() == phases[0] && b.phase().ordinal() == phases[1]);
                check(winner == -1 ? registry.snapshot() == before
                        : registry.snapshot().entries().equals(winner == 0 ? va : vb));
                check(before.entries().get(0).retired() && before.entries().get(1).retired());
            }
        }
        check(accepted == 53208 && denied == 110632);
        System.out.printf("PASS OWNED_PUBLICATION_TRACES histories=32768 transitions=163840 accepted=%d denied=%d%n",
                accepted, denied);
    }
    // The same exact reservation may have multiple preparations, but only
    // one registry may consume it, even when both CAS baselines are current.
    private static void verifySharedClaim() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 128; ++round) {
                var left = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var right = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var l0 = left.snapshot();
                var r0 = right.snapshot();
                var entries = List.of(live(3), live(4));
                var token = new CohortPublicationV1.BoundReservation(17, 0, new long[]{1, 2}, entries);
                var claim = staged(17, token);
                var a = left.prepareStaged(17, claim, token);
                var b = right.prepareStaged(17, claim, token);
                var retry = left.prepareStaged(17, claim, token);
                var start = new CountDownLatch(1);
                var x = pool.submit(() -> { start.await(); return left.commitStaged(a, 17, claim); });
                var y = pool.submit(() -> { start.await(); return right.commitStaged(b, 17, claim); });
                start.countDown();
                boolean wonLeft = x.get(5, TimeUnit.SECONDS);
                check(wonLeft != y.get(5, TimeUnit.SECONDS));
                check(wonLeft ? left.snapshot().entries().equals(entries) && right.snapshot() == r0
                        : right.snapshot().entries().equals(entries) && left.snapshot() == l0);
                check(!left.commitStaged(retry, 17, claim));
                reject(() -> claim.takeForDiscard(17));
                check(claim.phase() == CohortStagingClaimV1.Phase.CLOSED);
            }
        } finally { pool.shutdownNow(); }

        // No direct CAS authority; invalid tickets cannot consume a claim.
        var token = new CohortPublicationV1.BoundReservation(17, 0, new long[]{1,2}, List.of(live(3),live(4)));
        var claim = staged(17, token);
        var registry = new CohortPublicationV1(List.of(retired(1), retired(2)));
        var before = registry.snapshot();
        var p = registry.prepareStaged(17, claim, token);
        var other = new CohortPublicationV1(List.of(retired(1), retired(2)));
        var wrong = staged(17, new CohortStagingClaimV1.Reservation(17));
        check(!p.apply(null));
        check(!claim.commitPublication(18, p, registry));
        check(!claim.commitPublication(17, null, registry));
        check(!claim.commitPublication(17, p, other));
        check(!wrong.commitPublication(17, p, registry));
        check(registry.snapshot() == before && claim.ownsStaged(17, token));
        check(claim.takeForDiscard(17) == token);
        token.confirmCleanupReleased();
        claim.finishDiscard();
        System.out.println("PASS SHARED_CLAIM_PUBLICATION races=128 denied_transitions=5");
    }

    public static void main(String[] args) throws Exception {
        int rounds = 256;
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < rounds; ++round) {
                var registry = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var other = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var before = registry.snapshot();
                var next = List.of(live(3), live(4));
                var token = new CohortPublicationV1.BoundReservation(17, 0, new long[]{1, 2}, next);
                var claim = staged(17, token);
                var wrongClaim = staged(17, new CohortStagingClaimV1.Reservation(17));
                reject(() -> registry.prepareStaged(17, claim, new Object()));
                reject(() -> registry.prepareStaged(18, claim, token));
                var prepared = registry.prepareStaged(17, claim, token);
                check(!prepared.apply(null));
                check(!registry.commitStaged(prepared, 17, wrongClaim));
                check(!registry.commitStaged(prepared, 18, claim));
                check(!other.commitStaged(prepared, 17, claim));
                check(registry.snapshot() == before && claim.ownsStaged(17, token));
                // Force each ordering as well as actual competing calls.
                boolean published;
                if (round % 3 == 0) {
                    published = registry.commitStaged(prepared, 17, claim);
                    check(published);
                    reject(() -> claim.takeForDiscard(17));
                } else if (round % 3 == 1) {
                    check(claim.takeForDiscard(17) == token);
                    check(!registry.commitStaged(prepared, 17, claim));
                    token.confirmCleanupReleased();
                    claim.finishDiscard();
                    published = false;
                } else {
                    var start = new CountDownLatch(1);
                    var commit = pool.submit(() -> { start.await(); return registry.commitStaged(prepared, 17, claim); });
                    var discard = pool.submit(() -> {
                        start.await();
                        Object owned;
                        try { owned = claim.takeForDiscard(17); }
                        catch (IllegalStateException denied) { return false; }
                        check(owned == token);
                        token.confirmCleanupReleased();
                        claim.finishDiscard();
                        return true;
                    });
                    start.countDown();
                    published = commit.get(5, TimeUnit.SECONDS);
                    check(published != discard.get(5, TimeUnit.SECONDS));
                }
                check(claim.phase() == CohortStagingClaimV1.Phase.CLOSED);
                check(!registry.commitStaged(prepared, 17, claim));
                reject(() -> claim.takeForDiscard(17));
                check(!claim.canBegin(17));
                var after = registry.snapshot();
                check(published ? after.entries().equals(next) : after == before);
                // A competing claim changes the baseline; losing CAS must
                // not consume its reservation or falsely report cleanup.
                var staleRegistry = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var losingToken = new CohortPublicationV1.BoundReservation(21, 0, new long[]{1, 2}, next);
                var loser = staged(21, losingToken);
                var lost = staleRegistry.prepareStaged(21, loser, losingToken);
                var winningToken = new CohortPublicationV1.BoundReservation(22, 0, new long[]{1, 2}, List.of(live(5), live(6)));
                var winner = staged(22, winningToken);
                var won = staleRegistry.prepareStaged(22, winner, winningToken);
                check(staleRegistry.commitStaged(won, 22, winner));
                check(!staleRegistry.commitStaged(lost, 21, loser));
                check(loser.ownsStaged(21, losingToken));
                check(loser.takeForDiscard(21) == losingToken);
                losingToken.confirmCleanupReleased();
                loser.finishDiscard();
            }
        } finally { pool.shutdownNow(); }
        System.out.printf("PASS OWNED_COHORT_PUBLICATION rounds=%d ownership_races=%d stale_cleanup=%d%n",
                rounds, rounds / 3, rounds);
        verifyTraces();
        verifySharedClaim();
    }
}
