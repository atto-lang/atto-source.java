package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Real concurrent contention against all charge categories, with synthetic global counters. */
public final class ActorChargeLedgerMixedCheck {
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("ledger invariant failed");
    }

    public static void main(String[] args) throws Exception {
        var kinds = ActorChargeLedger.Kind.values();
        require(kinds.length == 5);
        long reservations = 0, rejections = 0, refunds = 0;
        try (var pool = Executors.newFixedThreadPool(kinds.length)) {
            for (int round = 0; round < 2000; round++) {
                var ledger = new ActorChargeLedger(3);
                var privateGlobal = new AtomicLong();
                var sharedGlobal = new AtomicLong();
                var gate = new CountDownLatch(1);
                var admissions = new ArrayList<Future<Boolean>>();
                for (var kind : kinds) {
                    var counter = kind == ActorChargeLedger.Kind.SLICE ? privateGlobal : sharedGlobal;
                    admissions.add(pool.submit(() -> {
                        if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("gate timeout");
                        try { ledger.reserve(kind, 1, counter::addAndGet); return true; }
                        catch (IllegalStateException expected) { return false; }
                    }));
                }
                gate.countDown();
                int accepted = 0;
                for (var admission : admissions) if (admission.get(5, TimeUnit.SECONDS)) accepted++;
                require(accepted == 3 && ledger.remaining() == 0);
                require(privateGlobal.get() == ledger.used(ActorChargeLedger.Kind.SLICE));
                require(privateGlobal.get() + sharedGlobal.get() == 3);
                reservations += accepted;
                rejections += kinds.length - accepted;
                var releases = new ArrayList<Future<?>>();
                for (var kind : kinds) {
                    long bytes = ledger.used(kind);
                    if (bytes == 0) continue;
                    var counter = kind == ActorChargeLedger.Kind.SLICE ? privateGlobal : sharedGlobal;
                    releases.add(pool.submit(() -> ledger.release(kind, bytes, n -> counter.addAndGet(-n))));
                }
                for (var release : releases) { release.get(5, TimeUnit.SECONDS); refunds++; }
                require(ledger.remaining() == 3 && privateGlobal.get() == 0 && sharedGlobal.get() == 0);
                for (var kind : kinds) require(ledger.used(kind) == 0);
            }
        }
        System.out.printf("rounds=2000 attempts=%d accepted=%d rejected=%d refunds=%d%n",
                reservations + rejections, reservations, rejections, refunds);
    }
}
