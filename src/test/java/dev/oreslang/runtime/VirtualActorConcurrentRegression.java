package dev.oreslang.runtime;

import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Host-only checks against the actual local registry; not guest execution. */
public final class VirtualActorConcurrentRegression {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("registry invariant violated");
    }
    private static void rejects(Runnable operation, Class<? extends RuntimeException> type) {
        try { operation.run(); }
        catch (RuntimeException e) { if (type.isInstance(e)) return; throw e; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) throws Exception {
        int rounds = 1000;
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                try (var r = new VirtualActorActivationRegistry("tenant", 1, 1)) {
                    var ref = r.resolve("Cart", "key");
                    var gate = new CyclicBarrier(2);
                    Callable<VirtualActorActivationRegistry.Activation> reserve = () -> {
                        gate.await(5, TimeUnit.SECONDS);
                        return r.activate(ref);
                    };
                    var f = pool.submit(reserve);
                    var g = pool.submit(reserve);
                    var a = f.get(5, TimeUnit.SECONDS);
                    var b = g.get(5, TimeUnit.SECONDS);
                    check(a.incarnation() == b.incarnation());
                    check(a.initializer() != b.initializer());
                    var owner = a.initializer() ? a : b;
                    var other = a.initializer() ? b : a;
                    rejects(() -> r.tryAdmit(other), IllegalStateException.class);
                    rejects(() -> r.publish(other), IllegalStateException.class);
                    r.publish(owner);
                    var admitGate = new CyclicBarrier(2);
                    Callable<VirtualActorActivationRegistry.Admission> admit = () -> {
                        admitGate.await(5, TimeUnit.SECONDS);
                        return r.tryAdmit(owner);
                    };
                    var x = pool.submit(admit);
                    var y = pool.submit(admit);
                    var first = x.get(5, TimeUnit.SECONDS);
                    var second = y.get(5, TimeUnit.SECONDS);
                    check((first == null) != (second == null));
                    check(r.outstanding(ref) == 1);
                    rejects(() -> r.deactivate(owner), IllegalStateException.class);
                    var ticket = first != null ? first : second;
                    ticket.settle(VirtualActorActivationRegistry.Disposition.PROCESSED);
                    ticket.settle(VirtualActorActivationRegistry.Disposition.PROCESSED);
                    rejects(() -> ticket.settle(VirtualActorActivationRegistry.Disposition.CANCELLED_NOTIFIED), IllegalStateException.class);
                    check(r.outstanding(ref) == 0);
                    r.deactivate(owner);
                    rejects(() -> r.tryAdmit(other), IllegalStateException.class);
                }
            }
        } finally {
            pool.shutdownNow();
            check(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        try (var r = new VirtualActorActivationRegistry("tenant", 1, 1)) {
            var ref = r.resolve("Cart", "key");
            var page = r.listPage(1, -1, null);
            var invalid = new VirtualActorActivationRegistry.Identity[] {
                new VirtualActorActivationRegistry.Identity("tenant", null, "key"),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", null),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", ""),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", "e\u0301"),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", "é".repeat(129)),
                new VirtualActorActivationRegistry.Identity("tenant", "x".repeat(129), "key"),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", "\ud800"),
                new VirtualActorActivationRegistry.Identity("tenant", "Cart", "x\u0000")
            };
            for (var id : invalid) {
                rejects(() -> r.inspectIdentity(id), IllegalArgumentException.class);
                rejects(() -> r.listPage(1, page.revision(), id), IllegalArgumentException.class);
                check(r.inspectExistingForHost(id) == null);
            }
            check(r.inspectIdentity(ref.identity()).isPresent());
            check(r.listPage(1, page.revision(), null).entries().size() == 1);
        }
        System.out.println("concurrent registry rounds: " + rounds + "; 8 invalid lookup identities rejected on 3 paths");
    }
}
