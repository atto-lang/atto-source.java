package dev.oreslang.runtime;

import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;

final class CheckManagedRestart {
    private static long checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
        checks++;
    }
    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException expected) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    private static boolean tryAdmit(ManagedRestartAdmission<Object> gate, CountDownLatch start)
            throws InterruptedException {
        start.await();
        try { gate.admit(); return true; }
        catch (IllegalStateException expected) { return false; }
    }
    public static void main(String[] args) throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 2000; i++) {
                var gate = new ManagedRestartAdmission<Object>();
                Object replacement = new String("same value");
                Object impostor = new String("same value");
                gate.requireUnmanaged();
                check(gate.replacement().isEmpty());
                reject(() -> gate.record(replacement));
                reject(() -> gate.requireExactReplacement(replacement));
                var start = new CountDownLatch(1);
                var one = pool.submit(() -> tryAdmit(gate, start));
                var two = pool.submit(() -> tryAdmit(gate, start));
                start.countDown();
                check(one.get() != two.get());
                reject(gate::requireUnmanaged);
                reject(gate::admit);
                check(gate.replacement().isEmpty());
                reject(() -> gate.requireExactReplacement(replacement));
                gate.record(replacement);
                check(gate.replacement().orElseThrow() == replacement);
                gate.requireExactReplacement(replacement);
                check(true);
                reject(() -> gate.requireExactReplacement(impostor));
                reject(() -> gate.record(impostor));
                reject(gate::requireUnmanaged);
                reject(gate::admit);
            }
        }
        System.out.println("MANAGED_RESTART_CHECKS=" + checks);
    }
}
