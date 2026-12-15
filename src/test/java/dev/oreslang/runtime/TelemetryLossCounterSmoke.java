package dev.oreslang.runtime;

public final class TelemetryLossCounterSmoke {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("loss invariant");
    }

    public static void main(String[] args) throws InterruptedException {
        var c = new TelemetryLossCounter(Integer.MAX_VALUE - 1);
        c.record();
        check(c.report().equals(new TelemetryLossCounter.Report(Integer.MAX_VALUE, false)));
        c.record();
        check(c.report().equals(new TelemetryLossCounter.Report(Integer.MAX_VALUE, true)));
        c.record();
        check(c.count() == Integer.MAX_VALUE && c.report().lowerBound());
        for (int distance = 0; distance <= 8; distance++) {
            var counter = new TelemetryLossCounter(Integer.MAX_VALUE - distance);
            final long initial = (long) Integer.MAX_VALUE - distance;
            for (int step = 0; step <= 16; step++) {
                var report = counter.report();
                check(report.count() == Math.min(initial + step, Integer.MAX_VALUE));
                check(report.lowerBound() == (initial + step > Integer.MAX_VALUE));
                counter.record();
            }
        }
        var parallel = new TelemetryLossCounter();
        Thread[] workers = new Thread[8];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                for (int j = 0; j < 10_000; j++) parallel.record();
            });
            workers[i].start();
        }
        for (Thread worker : workers) worker.join();
        check(parallel.report().equals(new TelemetryLossCounter.Report(80_000, false)));
        var boundary = new TelemetryLossCounter(Integer.MAX_VALUE - 1);
        Thread a = new Thread(boundary::record);
        Thread b = new Thread(boundary::record);
        a.start(); b.start(); a.join(); b.join();
        check(boundary.report().equals(new TelemetryLossCounter.Report(Integer.MAX_VALUE, true)));
        System.out.println("PASS loss boundary and concurrent increments");
    }
}
