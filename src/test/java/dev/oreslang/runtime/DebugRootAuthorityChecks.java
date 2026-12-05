package dev.oreslang.runtime;

import java.util.concurrent.atomic.AtomicReference;

/** Host scope checks, not proof of real CONTROL scheduler integration. */
public final class DebugRootAuthorityChecks {
    private static int checks;
    private static void yes(boolean condition) {
        if (!condition) throw new AssertionError("authority invariant failed at check " + checks);
        ++checks;
    }
    public static void main(String[] args) throws Exception {
        var a = new DebugRootAuthority();
        var b = new DebugRootAuthority();
        yes(!a.active() && !b.active() && !DebugRootAuthority.anyActive());
        for (int iteration = 0; iteration < 100; ++iteration) {
            int result = a.call(() -> {
                yes(a.active() && !b.active() && DebugRootAuthority.anyActive());
                yes(a.call(() -> a.active()));
                yes(a.active() && !b.active());
                yes(b.call(() -> b.active() && !a.active()));
                yes(a.active() && !b.active());
                var failure = new AtomicReference<Throwable>();
                Thread worker = new Thread(() -> {
                    try {
                        if (a.active() || b.active() || DebugRootAuthority.anyActive())
                            throw new AssertionError("authority inherited by unrelated thread");
                        b.call(() -> {
                            if (!b.active() || a.active()) throw new AssertionError("cross-context authority");
                            return null;
                        });
                        if (DebugRootAuthority.anyActive()) throw new AssertionError("worker scope leaked");
                    } catch (Throwable t) { failure.set(t); }
                });
                worker.setDaemon(true);
                worker.start(); worker.join(5000);
                yes(!worker.isAlive() && failure.get() == null);
                yes(a.active() && !b.active());
                try { b.call(() -> { throw new IllegalStateException("expected"); }); throw new AssertionError("missing failure"); }
                catch (IllegalStateException expected) { yes(a.active() && !b.active()); }
                return 42;
            });
            yes(result == 42);
            yes(!a.active() && !b.active() && !DebugRootAuthority.anyActive());
            try { a.call(() -> { throw new AssertionError("expected"); }); throw new IllegalStateException("missing failure"); }
            catch (AssertionError expected) { yes(!a.active() && !DebugRootAuthority.anyActive()); }
        }
        System.out.println("DebugRootAuthority: " + checks + " checks passed (host only)");
    }
}
