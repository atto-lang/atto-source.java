// Host-only Java NIO stop admission reference. No guest or payload I/O.
import java.nio.channels.Selector;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;

public final class ReactorStopReference {
    static void need(boolean ok) { if (!ok) throw new AssertionError(); }
    static final class Gate {
        static final long STOP = Long.MIN_VALUE;
        final AtomicLong state = new AtomicLong();
        boolean enter() {
            for (;;) {
                long n = state.get();
                if (n < 0) return false;
                need(n < Long.MAX_VALUE);
                if (state.compareAndSet(n, n + 1)) return true;
            }
        }
        void leave() { need((state.getAndDecrement() & Long.MAX_VALUE) > 0); }
        void seal() { state.getAndUpdate(n -> n | STOP); }
        boolean quiescent() { return state.get() == STOP; }
    }
    public static void main(String[] args) throws Exception {
        Gate control = new Gate();
        need(control.enter()); control.seal();
        need(!control.enter() && !control.quiescent());
        control.leave(); need(control.quiescent());
        long admitted = 0, denied = 0;
        for (int trial = 0; trial < 1000; trial++) {
            Gate gate = new Gate();
            CountDownLatch start = new CountDownLatch(1), ready = new CountDownLatch(3);
            AtomicInteger attempts = new AtomicInteger(), notified = new AtomicInteger(), rejected = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();
            try (Selector selector = Selector.open()) {
                Thread[] workers = new Thread[3];
                for (int i = 0; i < workers.length; i++) {
                    workers[i] = new Thread(() -> {
                        try {
                            ready.countDown(); start.await();
                            for (int j = 0; j < 8; j++) {
                                attempts.incrementAndGet();
                                if (!gate.enter()) { rejected.incrementAndGet(); continue; }
                                try {
                                    if ((j & 1) == 0) Thread.yield();
                                    need(selector.isOpen()); selector.wakeup();
                                    notified.incrementAndGet();
                                } finally { gate.leave(); }
                            }
                        } catch (Throwable e) { failed.incrementAndGet(); }
                    });
                    workers[i].setDaemon(true); workers[i].start();
                }
                ready.await(); start.countDown();
                if ((trial & 1) != 0) while (attempts.get() == 0) Thread.yield();
                gate.seal(); need(!gate.enter());
                while (!gate.quiescent()) Thread.yield();
                // Explicit close before join tests rejection while callers remain alive.
                closeSelector(selector);
                for (Thread t : workers) { t.join(5000); need(!t.isAlive()); }
                need(failed.get() == 0 && !selector.isOpen());
                need(notified.get() + rejected.get() == 24);
                admitted += notified.get(); denied += rejected.get();
            }
        }
        need(admitted + denied == 24000 && denied > 0);
        System.out.printf("JAVA_STOP_PASS trials=1000 admitted=%d denied=%d%n", admitted, denied);
    }
    static void closeSelector(Selector s) throws java.io.IOException { s.close(); }
}
