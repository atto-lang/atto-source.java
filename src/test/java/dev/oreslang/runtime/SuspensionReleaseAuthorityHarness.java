package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static dev.oreslang.runtime.SuspensionReleaseAuthority.*;

/** Dependency-free executable tests, also invoked by the scheduler JUnit suite. */
final class SuspensionReleaseAuthorityHarness {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    static void verify() throws Exception {
        AtomicLong word = new AtomicLong();
        int permutations = 0;
        for (int a = 0; a < 4; a++) for (int b = 0; b < 4; b++)
            for (int c = 0; c < 4; c++) for (int d = 0; d < 4; d++) {
                if (a == b || a == c || a == d || b == c || b == d || c == d) continue;
                long epoch = begin(word);
                check(epoch > 0 && begin(word) == 0 && !retireQuiescent(word, epoch));
                check(release(word, epoch - 1) == REJECTED);
                check(publish(word, epoch - 1, READY) == REJECTED);
                check(publish(word, epoch, 0) == REJECTED);
                boolean released = false, won = false;
                for (int e : new int[]{a,b,c,d}) {
                    if (e == 0) {
                        check(release(word, epoch) == (won ? HANDOFF : PARKED));
                        released = true;
                        check(release(word, epoch) == REJECTED);
                    } else {
                        check(publish(word, epoch, e) == (won ? REJECTED : released ? AFTER_PARK : BEFORE_RELEASE));
                        won = true;
                    }
                }
                check(retireQuiescent(word, epoch));
                check(!retireQuiescent(word, epoch) && release(word, epoch) == REJECTED);
                check(publish(word, epoch, READY) == REJECTED);
                permutations++;
            }
        check(permutations == 24);
        int races = 1000;
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < races; i++) {
                long epoch = begin(word);
                check(epoch > 0);
                var start = new CountDownLatch(1);
                var release = pool.submit(() -> { start.await(); return release(word, epoch); });
                var ready = pool.submit(() -> { start.await(); return publish(word, epoch, READY); });
                var cancel = pool.submit(() -> { start.await(); return publish(word, epoch, CANCELLED); });
                var fail = pool.submit(() -> { start.await(); return publish(word, epoch, FAILED); });
                start.countDown();
                int r = release.get(5, TimeUnit.SECONDS);
                int winners = 0;
                for (int result : new int[]{ready.get(5, TimeUnit.SECONDS), cancel.get(5, TimeUnit.SECONDS), fail.get(5, TimeUnit.SECONDS)}) {
                    if (result != REJECTED) {
                        winners++;
                        check((r == PARKED && result == AFTER_PARK) || (r == HANDOFF && result == BEFORE_RELEASE));
                    }
                }
                check(winners == 1 && retireQuiescent(word, epoch));
            }
        }
        AtomicLong exhausted = new AtomicLong(((Long.MAX_VALUE >>> 4) << 4) | 15);
        check(begin(exhausted) == 0);
        System.out.println("SUSPENSION_RELEASE_AUTHORITY_PASS permutations=" + permutations + " concurrent=" + races);
    }

    public static void main(String[] args) throws Exception { verify(); }
}
