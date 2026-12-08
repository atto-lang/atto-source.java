import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/** Host-only JVM reference: SPSC, not production ActorRuntime or Native Image. */
public final class MailboxSpscHandoffV1 {
    private static final int CAP = 8, N = 200_000;
    private static final class Slot { int ready; long seq, check; }
    private static final class Queue {
        final Slot[] slots = new Slot[CAP];
        int done, consumed;
        Queue() { for (int i = 0; i < CAP; i++) slots[i] = new Slot(); }
    }
    private static final VarHandle READY, DONE;
    static {
        try {
            READY = MethodHandles.lookup().findVarHandle(Slot.class, "ready", int.class);
            DONE = MethodHandles.lookup().findVarHandle(Queue.class, "done", int.class);
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    private static long checksum(long x) {
        return (x * 0x9e3779b97f4a7c15L) ^ 0xa5a55a5a12345678L;
    }
    private static void require(boolean ok) { if (!ok) throw new AssertionError("mailbox invariant"); }
    private static void produce(Queue q) {
        for (int i = 0; i < N; i++) {
            Slot s = q.slots[i % CAP];
            while ((int) READY.getAcquire(s) != 0) Thread.onSpinWait();
            s.seq = i; s.check = checksum(i);
            READY.setRelease(s, 1);
        }
        DONE.setRelease(q, 1);
    }
    private static void consume(Queue q) {
        int i = 0;
        for (;;) {
            Slot s = q.slots[i % CAP];
            if ((int) READY.getAcquire(s) == 0) {
                if ((int) DONE.getAcquire(q) != 0) {
                    if ((int) READY.getAcquire(s) == 0) break;
                } else { Thread.onSpinWait(); continue; }
            }
            require(i < N && s.seq == i && s.check == checksum(i));
            READY.setRelease(s, 0);
            i++;
        }
        q.consumed = i;
    }
    public static void main(String[] args) throws InterruptedException {
        for (int round = 0; round < 4; round++) {
            Queue q = new Queue();
            Thread p = new Thread(() -> produce(q));
            Thread c = new Thread(() -> consume(q));
            Thread.UncaughtExceptionHandler fail = (t,e) -> { e.printStackTrace(); System.exit(1); };
            p.setUncaughtExceptionHandler(fail); c.setUncaughtExceptionHandler(fail);
            p.start(); c.start(); p.join(); c.join();
            require(q.consumed == N);
            for (Slot s : q.slots) require((int) READY.getAcquire(s) == 0);
        }
        System.out.printf("messages=%d rounds=4 capacity=%d JVM VarHandle acquire/release%n", 4*N, CAP);
    }
}
