// Host-only Java counterpart to the Linux eventfd reference. No guest execution.
import java.nio.channels.Selector;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class ReactorSelectorReference {
    static void need(boolean ok) { if (!ok) throw new AssertionError(); }
    static final class Ring {
        final long[] slots;
        final AtomicLong head = new AtomicLong(), tail = new AtomicLong();
        Ring(int capacity) { slots = new long[capacity]; }
        boolean push(long v) {
            long t = tail.getPlain();
            if (t - head.getAcquire() == slots.length) return false;
            slots[(int)(t % slots.length)] = v;
            tail.setRelease(t + 1);
            return true;
        }
        long pop() {
            long h = head.getPlain();
            if (h == tail.getAcquire()) return -1;
            long v = slots[(int)(h % slots.length)];
            head.setRelease(h + 1);
            return v;
        }
    }
    static void run(int cap, boolean coalesce, boolean perturb) throws Exception {
        final int count = 100000;
        Ring q = new Ring(cap);
        AtomicBoolean armed = new AtomicBoolean();
        long[] signals = {0};
        try (Selector selector = Selector.open()) {
            Thread producer = new Thread(() -> {
                for (int i = 0; i < count; i++) {
                    while (!q.push(i)) Thread.yield();
                    if (perturb && i % 7 == 0) Thread.yield();
                    if (!coalesce || armed.getAndSet(false)) {
                        selector.wakeup();
                        signals[0]++;
                    }
                }
            });
            // A failed consumer must not leave a producer keeping the process alive.
            producer.setDaemon(true);
            producer.start();
            long expected = 0, waits = 0;
            long deadline = System.nanoTime() + 20_000_000_000L;
            while (expected < count) {
                need(System.nanoTime() - deadline < 0);
                long v = q.pop();
                if (v >= 0) { need(v == expected++); continue; }
                // selectNow consumes a pending wakeup before arming the next wait.
                selector.selectNow();
                if (perturb) Thread.yield();
                armed.getAndSet(true);
                if (perturb) Thread.yield();
                v = q.pop();
                if (v >= 0) {
                    armed.getAndSet(false);
                    need(v == expected++);
                    continue;
                }
                if (perturb) Thread.yield();
                // A wakeup delivered before select remains pending. A zero result
                // is normal; the external process timeout detects stranded progress.
                selector.select();
                waits++;
                armed.getAndSet(false);
            }
            producer.join(5000);
            need(!producer.isAlive() && q.pop() == -1);
            need(signals[0] <= count && (coalesce || signals[0] == count));
            System.out.printf("SELECTOR_PASS cap=%d coalesce=%s perturb=%s transfers=%d signals=%d waits=%d%n",
                    cap, coalesce, perturb, count, signals[0], waits);
        }
    }
    public static void main(String[] args) throws Exception {
        for (boolean perturb : new boolean[]{false, true}) {
            for (int cap : new int[]{1, 64}) {
                run(cap, false, perturb);
                run(cap, true, perturb);
            }
        }
    }
}
