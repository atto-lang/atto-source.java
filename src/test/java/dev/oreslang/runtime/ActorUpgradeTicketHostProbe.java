package dev.oreslang.runtime;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Host-only regression: exact lease and candidate identity, not guest hot loading. */
final class ActorUpgradeTicketHostProbe {
    private static ActorUpgradeEpochGate.Image image(char code) {
        return new ActorUpgradeEpochGate.Image(String.valueOf(code).repeat(64),
                "1".repeat(64), "2".repeat(64), "3".repeat(64));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejected(Runnable operation) {
        try { operation.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("stale or closed candidate was accepted");
    }

    static void run() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 128; round++) {
                try (var gate = new ActorUpgradeEpochGate(42, image('a'));
                     var sibling = new ActorUpgradeEpochGate(42, image('a'))) {
                    var stale = gate.pin();
                    stale.close();
                    var current = gate.pin();
                    check(stale.epoch() == current.epoch(), "must exercise same generation");
                    var abandoned = gate.prepare(image('b'));
                    gate.abort(abandoned);
                    var candidate = gate.prepare(image('b'));
                    rejected(() -> gate.publish(abandoned));
                    rejected(() -> gate.abort(abandoned));
                    check(gate.frozen(), "stale abort changed freeze");
                    check(!sibling.permits(current), "foreign lease accepted");
                    var otherCandidate = sibling.prepare(image('b'));
                    rejected(() -> gate.publish(otherCandidate));
                    var duplicate = pool.submit(() -> {
                        for (int i = 0; i < 64; i++) stale.close();
                    });
                    var publisher = pool.submit(() -> {
                        for (int i = 0; i < 64; i++) {
                            check(!gate.publish(candidate), "published before current lease drained");
                        }
                    });
                    duplicate.get(5, TimeUnit.SECONDS);
                    publisher.get(5, TimeUnit.SECONDS);
                    check(gate.livePins() == 1 && gate.permits(current), "duplicate released current lease");
                    check(!gate.permits(stale), "released lease regained authority");
                    current.close();
                    check(gate.publish(candidate), "drained publication rejected");
                    check(gate.epoch() == 2 && gate.actorIdentity() == 42, "wrong committed identity");
                    check(sibling.epoch() == 1 && sibling.image().equals(image('a')), "sibling changed");
                    var pending = gate.pin();
                    var next = gate.prepare(image('c'));
                    gate.close();
                    rejected(() -> gate.publish(next));
                    rejected(gate::pin);
                    check(!gate.retired(), "STOP retired outstanding lease");
                    pending.close();
                    check(gate.retired(), "STOP failed to retire drained gate");
                    check(gate.image().equals(image('b')), "STOP published candidate");
                }
            }
        } finally {
            pool.shutdownNow();
            check(pool.awaitTermination(5, TimeUnit.SECONDS), "workers did not terminate");
        }
    }

    public static void main(String[] args) throws Exception {
        run();
        System.out.println("HOST_GATE_ONLY PASS: 128 rounds; 8192 duplicate closes; 8192 blocked publications");
    }
}
