package dev.oreslang.runtime;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the production TaskCancellation class without scheduler dependencies. */
public final class TaskCancellationRuntimeLitmus {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("runtime cancellation invariant");
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 300; i++) {
            TaskCancellation root = new TaskCancellation();
            TaskCancellation[] children = new TaskCancellation[64];
            AtomicInteger revoked = new AtomicInteger(), observed = new AtomicInteger();
            AtomicInteger fullyPublished = new AtomicInteger();
            for (int j = 0; j < children.length; j++) {
                TaskCancellation child = root.child();
                children[j] = child;
                child.onRevoke(revoked::incrementAndGet);
                child.onCancel(() -> {
                    if (revoked.get() == children.length) observed.incrementAndGet();
                });
            }
            root.onRevoke(() -> {
                for (TaskCancellation child : children)
                    if ("first".equals(child.cancellationReason())) fullyPublished.incrementAndGet();
            });
            TaskCancellation independent = new TaskCancellation();
            TaskCancellation transferred = root.child();
            transferred.adoptInto(independent);
            check(!root.isCancelled() && root.cancellationReason() == null);
            FutureTask<Void> observer = new FutureTask<>(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!root.isCancelled()) {
                    if (System.nanoTime() - deadline >= 0) throw new AssertionError("timeout");
                    Thread.onSpinWait();
                }
                for (TaskCancellation child : children) {
                    check(child.isCancelled());
                    check("first".equals(child.cancellationReason()));
                }
                check(!transferred.isCancelled());
                return null;
            });
            new Thread(observer).start();
            check(root.cancel("first"));
            observer.get(5, TimeUnit.SECONDS);
            check(!root.cancel("second") && "first".equals(root.cancellationReason()));
            check(fullyPublished.get() == children.length);
            check(revoked.get() == children.length && observed.get() == children.length);
            check(root.ownedChildCount() == 0);
            TaskCancellation late = root.child();
            check(late.isCancelled() && "first".equals(late.cancellationReason()));
            late.retire();
            AtomicInteger drained = new AtomicInteger();
            check(!root.sealAndObserveChildQuiescence(drained::incrementAndGet));
            for (TaskCancellation child : children) child.retire();
            check(drained.get() == 1);
            root.retire();
            check(independent.cancel("other") && "other".equals(transferred.cancellationReason()));
            transferred.retire();
            independent.retire();
        }
        System.out.println("TASK_CANCELLATION_RUNTIME_LITMUS_PASS iterations=300 children=64");
    }
}
