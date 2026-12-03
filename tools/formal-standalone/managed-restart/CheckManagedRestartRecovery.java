package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class CheckManagedRestartRecovery {
    private static long checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
        checks++;
    }
    private static boolean accepts(Runnable action) {
        try { action.run(); return true; }
        catch (IllegalStateException expected) { return false; }
    }
    private static void reject(Runnable action) { check(!accepts(action)); }

    public static void main(String[] args) throws Exception {
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 2000; i++) {
                var gate = new ManagedRestartAdmission<Object>();
                Object value = new Object();
                gate.requireUnmanaged();
                reject(gate::requireDeferred);
                reject(() -> gate.record(value));
                gate.defer();
                gate.defer();
                gate.requireDeferred();
                reject(gate::requireUnmanaged);
                check(gate.replacement().isEmpty());
                reject(() -> gate.requireExactReplacement(value));
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return accepts(gate::admit); });
                var b = pool.submit(() -> { start.await(); return accepts(gate::admit); });
                var c = pool.submit(() -> { start.await(); return accepts(gate::defer); });
                start.countDown();
                check(a.get(5, TimeUnit.SECONDS) != b.get(5, TimeUnit.SECONDS));
                c.get(5, TimeUnit.SECONDS);
                reject(gate::requireDeferred);
                reject(gate::requireUnmanaged);
                reject(gate::defer);
                reject(gate::admit);
                check(gate.replacement().isEmpty());
                gate.record(value);
                check(gate.replacement().orElseThrow() == value);
                gate.requireExactReplacement(value);
                reject(() -> gate.record(new Object()));
                reject(() -> gate.requireExactReplacement(new Object()));
                reject(gate::requireDeferred);
                reject(gate::requireUnmanaged);
            }
        }
        System.out.println("MANAGED_RESTART_RECOVERY_CHECKS=" + checks);
    }
}
