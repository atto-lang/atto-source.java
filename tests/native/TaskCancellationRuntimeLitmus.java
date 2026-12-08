package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the production TaskCancellation class without scheduler dependencies. */
public final class TaskCancellationRuntimeLitmus {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("runtime cancellation invariant");
    }

    private static void nestedCancellationAndFatalRecovery() {
        for (int i = 0; i < 100; i++) {
            TaskCancellation root = new TaskCancellation();
            TaskCancellation first = new TaskCancellation();
            TaskCancellation second = new TaskCancellation();
            List<Integer> order = new ArrayList<>();
            LinkageError fatal = new LinkageError("first fatal");
            root.onCancel(() -> {
                order.add(0);
                first.cancel("nested-first");
                second.cancel("nested-second");
                throw fatal;
            });
            root.onCancel(() -> order.add(1));
            first.onRevoke(() -> {
                order.add(2);
                throw new LinkageError("second fatal");
            });
            second.onRevoke(() -> order.add(3));
            TaskCancellation.Subscription removed = second.onCancel(() -> order.add(99));
            removed.close();
            second.onCancel(() -> order.add(4));
            try { root.cancel("root"); throw new AssertionError("fatal lost"); }
            catch (LinkageError actual) { check(actual == fatal); }
            check(order.equals(List.of(0, 1, 2, 3, 4)));
            check("nested-first".equals(first.cancellationReason()));
            check("nested-second".equals(second.cancellationReason()));
            root.retire(); first.retire(); second.retire();
        }
        TaskCancellation root = new TaskCancellation();
        TaskCancellation previous = root;
        for (int i = 0; i < 8000; i++) {
            TaskCancellation next = new TaskCancellation();
            next.linkCancellationFrom(previous);
            previous = next;
        }
        check(root.cancel("stop"));
        check(previous.isCancelled());
        check("linked:stop".equals(previous.cancellationReason()));
        System.out.println("TASK_CANCELLATION_NESTED_RUNTIME_PASS rounds=100 chain=8000");
    }

    public static void main(String[] args) throws Exception {
        nestedCancellationAndFatalRecovery();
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
