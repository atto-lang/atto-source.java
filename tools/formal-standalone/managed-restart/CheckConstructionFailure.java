package dev.oreslang.runtime;

import java.util.concurrent.*;

final class CheckConstructionFailure {
    static long checks;
    static void check(boolean value) {
        if (!value) throw new AssertionError("check " + checks);
        checks++;
    }
    static boolean accepts(Runnable r) {
        try { r.run(); return true; }
        catch (IllegalStateException expected) { return false; }
    }
    static void reject(Runnable r) { check(!accepts(r)); }
    public static void main(String[] args) throws Exception {
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (var reason : ManagedRestartConstructionFailure.values()) {
                for (int i=0; i<1000; i++) {
                    var gate = new ManagedRestartAdmission<Object>();
                    var replacement = new Object();
                    check(gate.constructionFailure().isEmpty());
                    reject(() -> gate.rejectBeforeConstruction(reason));
                    gate.defer();
                    reject(() -> gate.rejectBeforeConstruction(reason));
                    gate.admit();
                    reject(gate::requireConstructionFailure);
                    var start = new CountDownLatch(1);
                    var a = pool.submit(() -> { start.await(); return accepts(() -> gate.rejectBeforeConstruction(reason)); });
                    var b = pool.submit(() -> { start.await(); return accepts(() -> gate.record(replacement)); });
                    var c = pool.submit(() -> { start.await(); return accepts(() -> gate.rejectBeforeConstruction(reason)); });
                    start.countDown();
                    boolean rejectedA = a.get(5, TimeUnit.SECONDS);
                    boolean recorded = b.get(5, TimeUnit.SECONDS);
                    boolean rejectedC = c.get(5, TimeUnit.SECONDS);
                    check((rejectedA?1:0)+(recorded?1:0)+(rejectedC?1:0)==1);
                    if (recorded) {
                        check(gate.replacement().orElseThrow()==replacement);
                        check(gate.constructionFailure().isEmpty());
                        reject(gate::requireConstructionFailure);
                    } else {
                        check(gate.constructionFailure().orElseThrow()==reason);
                        check(gate.replacement().isEmpty());
                        gate.requireConstructionFailure(); check(true);
                    }
                    reject(gate::requireAdmittedUnrecorded);
                    reject(gate::admit);
                    reject(gate::defer);
                    reject(gate::requireUnmanaged);
                    reject(() -> gate.record(replacement));
                    reject(() -> gate.rejectBeforeConstruction(reason));
                }
            }
        }
        System.out.println("PRECONSTRUCTION_RACES=3000 CHECKS="+checks);
    }
}
