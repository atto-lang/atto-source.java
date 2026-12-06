import dev.oreslang.runtime.SupervisorMiddlewarePolicySlot;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class CheckPolicySlotDrain {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("drain invariant"); }
    private static void waitFor(CountDownLatch go) {
        try { require(go.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static void empty() {
        var slot = new SupervisorMiddlewarePolicySlot<>(1L, "a", 2, 2);
        var done = slot.drained().toCompletableFuture();
        require(!done.isDone());
        slot.seal(); done.join();
        require(slot.isDrained() && slot.retainedGenerations() == 0);
        slot.seal(); slot.drained().toCompletableFuture().join();
    }
    private static void pinned(int action) {
        var slot = new SupervisorMiddlewarePolicySlot<>(1L, "a", 2, 2);
        var old = slot.acquire();
        require(slot.publish(1, "b"));
        var fresh = slot.acquire();
        var done = slot.drained().toCompletableFuture();
        var observer = slot.drained().toCompletableFuture();
        switch (action) {
            case 0 -> require(observer.cancel(false));
            case 1 -> require(observer.complete(null));
            case 2 -> require(observer.completeExceptionally(new IllegalStateException("observer")));
            default -> throw new AssertionError();
        }
        slot.seal();
        require(!done.isDone() && !slot.isDrained());
        require(old.policy().equals("a") && fresh.policy().equals("b"));
        old.releaseAfterCleanup();
        require(!done.isDone() && slot.retainedGenerations() == 1);
        var callback = done.thenRun(() -> {
            require(!Thread.holdsLock(slot));
            require(slot.isDrained() && slot.activePins() == 0 && slot.retainedGenerations() == 0);
        });
        fresh.releaseAfterCleanup();
        callback.join();
        slot.drained().toCompletableFuture().join();
    }
    public static void main(String[] args) throws Exception {
        empty(); for (int i=0;i<3;i++) pinned(i);
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i=0;i<1024;i++) {
                var slot = new SupervisorMiddlewarePolicySlot<>(1L, "a", 2, 2);
                var first = slot.acquire(); var second = slot.acquire();
                var done = slot.drained().toCompletableFuture();
                var callbacks = new AtomicInteger();
                var checked = done.thenRun(() -> {
                    require(!Thread.holdsLock(slot));
                    require(slot.isSealed() && slot.activePins()==0 && slot.retainedGenerations()==0);
                    callbacks.incrementAndGet();
                });
                var go = new CountDownLatch(1);
                var a = pool.submit(() -> { waitFor(go); slot.seal(); });
                var b = pool.submit(() -> { waitFor(go); first.releaseAfterCleanup(); });
                var c = pool.submit(() -> { waitFor(go); second.releaseAfterCleanup(); });
                go.countDown();
                a.get(5,TimeUnit.SECONDS); b.get(5,TimeUnit.SECONDS); c.get(5,TimeUnit.SECONDS);
                checked.get(5,TimeUnit.SECONDS);
                require(callbacks.get()==1 && slot.isDrained());
            }
        }
        System.out.println("PASS: 4 deterministic groups; 1024 concurrent seal/final-release trials");
    }
}
