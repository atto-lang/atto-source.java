package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;

public final class ReliableAdmissionUnwindCheck {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("unwind invariant failed");
    }

    public static void main(String[] args) {
        int cases = 0, callbacks = 0, suppressed = 0;
        for (int n = 0; n <= 8; n++) {
            List<Integer> entries = new ArrayList<>();
            for (int i = 0; i < n; i++) entries.add(i);
            for (int start = 0; start <= n; start++) {
                for (int mask = 0; mask < (1 << n); mask++) {
                    final int failures = mask;
                    RuntimeException primary = new IllegalStateException("primary");
                    List<Integer> visited = new ArrayList<>();
                    ReliableAdmissionUnwind.releaseFrom(entries, start, i -> {
                        visited.add(i);
                        if ((failures & (1 << i)) != 0) {
                            if ((i & 1) == 0) throw new IllegalStateException("cleanup-" + i);
                            throw new AssertionError("cleanup-" + i);
                        }
                    }, primary);
                    check(visited.equals(entries.subList(start, n)));
                    int expected = Integer.bitCount(mask >>> start);
                    check(primary.getSuppressed().length == expected);
                    int j = 0;
                    for (int i = start; i < n; i++) {
                        if ((mask & (1 << i)) != 0)
                            check(primary.getSuppressed()[j++].getMessage().equals("cleanup-" + i));
                    }
                    cases++;
                    callbacks += visited.size();
                    suppressed += expected;
                }
            }
        }
        RuntimeException same = new IllegalStateException("same");
        ReliableAdmissionUnwind.attempt(same, () -> { throw same; });
        check(same.getSuppressed().length == 0);
        int[] credits = {1};
        RuntimeException failedRetain = new IllegalStateException("retain rejected");
        ReliableAdmissionUnwind.attempt(failedRetain, () -> credits[0]--);
        check(credits[0] == 0 && failedRetain.getSuppressed().length == 0);
        System.out.printf("UNWIND_PASS cases=%d callbacks=%d suppressed=%d self_suppression=1 failed_retain=1%n", cases, callbacks, suppressed);
    }
}
