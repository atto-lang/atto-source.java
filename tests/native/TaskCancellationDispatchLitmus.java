package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class TaskCancellationDispatchLitmus {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("dispatch invariant");
    }

    private static void chain(AtomicInteger count, int left) {
        count.incrementAndGet();
        if (left > 1) TaskCancellationDispatch.dispatch(() -> chain(count, left - 1));
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 300; i++) {
            List<Integer> order = new ArrayList<>();
            TaskCancellationDispatch.Prepared abandoned = TaskCancellationDispatch.prepare(() -> order.add(99));
            abandoned.discard();
            LinkageError expected = new LinkageError("first");
            TaskCancellationDispatch.Prepared root = TaskCancellationDispatch.prepare(() -> {
                order.add(1);
                TaskCancellationDispatch.Prepared dropped = TaskCancellationDispatch.prepare(() -> order.add(98));
                dropped.discard();
                TaskCancellationDispatch.dispatch(() -> {
                    order.add(2);
                    TaskCancellationDispatch.dispatch(() -> order.add(4));
                });
                TaskCancellationDispatch.dispatch(() -> { order.add(3); throw new LinkageError("second"); });
                throw expected;
            });
            check(order.isEmpty());
            try { root.submit(); throw new AssertionError("fatal lost"); }
            catch (LinkageError actual) { check(actual == expected); }
            check(order.equals(List.of(1, 2, 3, 4)));
            TaskCancellationDispatch.dispatch(() -> order.add(5));
            check(order.equals(List.of(1, 2, 3, 4, 5)));
            try { root.submit(); throw new AssertionError("duplicate submission"); }
            catch (IllegalStateException expectedState) { /* settled */ }
        }
        AtomicInteger count = new AtomicInteger();
        TaskCancellationDispatch.dispatch(() -> chain(count, 8000));
        check(count.get() == 8000);
        TaskCancellationDispatch.Prepared held = TaskCancellationDispatch.prepare(() -> count.incrementAndGet());
        FutureTask<Void> other = new FutureTask<>(() -> {
            TaskCancellationDispatch.dispatch(() -> count.incrementAndGet());
            return null;
        });
        new Thread(other).start();
        other.get(5, TimeUnit.SECONDS);
        check(count.get() == 8001);
        held.submit();
        check(count.get() == 8002);
        System.out.println("TASK_CANCELLATION_DISPATCH_LITMUS_PASS rounds=300 chain=8000");
    }
}
