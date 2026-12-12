package dev.oreslang.runtime;

/** Source-local standalone regression; no compiler or distributed runtime claims. */
public final class VirtualActorRegisteredSlotRegression {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("registry invariant violated");
    }
    private static void rejects(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("expected stale or ineligible reference rejection");
    }
    public static void main(String[] args) {
        int checks = 0;
        try (var r = new VirtualActorActivationRegistry("tenant", 1, 1)) {
            var old = r.resolve("Cart", "one");
            r.discardUnactivated(old);
            var current = r.resolve("Cart", "one");
            rejects(() -> r.activate(old)); checks++;
            rejects(() -> r.inspect(old)); checks++;
            rejects(() -> r.inspectForHost(old)); checks++;
            rejects(() -> r.outstanding(old)); checks++;
            check(r.inspect(current).latestIncarnation() == 0); checks++;
            var a = r.activate(current);
            r.abort(a);
            rejects(() -> r.discardUnactivated(current)); checks++;
            var b = r.activate(current);
            check(b.incarnation() > a.incarnation()); checks++;
            rejects(() -> r.publish(a)); checks++;
            r.publish(b);
            check(r.inspect(current).published()); checks++;
            r.deactivate(b);
        }
        System.out.println("registered-slot lifecycle checks: " + checks);
    }
}
