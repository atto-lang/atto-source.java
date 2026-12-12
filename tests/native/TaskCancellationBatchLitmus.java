package dev.oreslang.runtime;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Standalone publication litmus; no test framework or scheduler required. */
public final class TaskCancellationBatchLitmus {
    private static final class Slot {
        volatile TaskCancellationBatch batch;
        String reason() {
            TaskCancellationBatch snapshot = batch;
            return snapshot == null ? null : snapshot.reasonIfCommitted();
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("publication invariant");
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 1000; i++) {
            Slot first = new Slot(), second = new Slot();
            TaskCancellationBatch batch = new TaskCancellationBatch("shutdown");
            check(first.reason() == null && second.reason() == null);
            first.batch = batch;
            FutureTask<Void> reader = new FutureTask<>(() -> {
                check(first.reason() == null && second.reason() == null);
                return null;
            });
            new Thread(reader).start();
            reader.get(5, TimeUnit.SECONDS);
            second.batch = batch;
            check(first.reason() == null && second.reason() == null);
            FutureTask<Void> observer = new FutureTask<>(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (first.reason() == null) {
                    if (System.nanoTime() - deadline >= 0) throw new AssertionError("timeout");
                    Thread.onSpinWait();
                }
                check("shutdown".equals(first.reason()));
                check("shutdown".equals(second.reason()));
                return null;
            });
            new Thread(observer).start();
            batch.commit();
            observer.get(5, TimeUnit.SECONDS);
        }
        System.out.println("TASK_CANCELLATION_BATCH_LITMUS_PASS iterations=1000");
    }
}
