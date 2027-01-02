package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;

/**
 * SIGTERM and SIGINT end a program like a failed {@code main}: what waits runs
 * its cleanup, and the actors tear down. Only the command line uses this. It
 * owns its process; a host that embeds programs decides about its own.
 */
public final class ProgramStop {
    /** One limit for the cleanup of all receives and tasks and for every tear_down. */
    static final long LIMIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** After the limit the output that the program holds is still written. */
    private static final long WRITE_NANOS = TimeUnit.SECONDS.toNanos(3);

    private static Running current; // guarded by ProgramStop.class
    private static boolean requested; // guarded by ProgramStop.class

    private ProgramStop() { }

    /** The program that runs now. */
    static final class Running implements AutoCloseable {
        private Runnable stop; // guarded by ProgramStop.class
        private boolean cleaned; // guarded by ProgramStop.class

        /** From now on the program can be stopped. At once if the signal came before. */
        void stopWith(Runnable action) {
            boolean now;
            synchronized (ProgramStop.class) {
                stop = action;
                now = requested;
            }
            if (now) action.run();
        }

        /** Everything has cleaned up and its output is written. A stopped process does not wait for the rest. */
        void cleaned() {
            synchronized (ProgramStop.class) {
                cleaned = true;
                ProgramStop.class.notifyAll();
            }
        }

        @Override public void close() {
            synchronized (ProgramStop.class) {
                if (current == this) current = null;
                ProgramStop.class.notifyAll();
            }
        }
    }

    static Running enter() {
        synchronized (ProgramStop.class) {
            return current = new Running();
        }
    }

    public static boolean requested() {
        synchronized (ProgramStop.class) { return requested; }
    }

    /** The JVM runs its shutdown hooks on a signal and keeps the exit status of the signal. */
    public static void onSignal() {
        Runtime.getRuntime().addShutdownHook(new Thread(ProgramStop::stopAndWait, "atto-program-stop"));
    }

    private static void stopAndWait() {
        Runnable stop;
        synchronized (ProgramStop.class) {
            if (current == null) return;
            requested = true;
            stop = current.stop;
        }
        if (stop != null) stop.run();
        long deadline = System.nanoTime() + LIMIT_NANOS + WRITE_NANOS;
        synchronized (ProgramStop.class) {
            while (current != null && !current.cleaned) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return;
                try {
                    TimeUnit.NANOSECONDS.timedWait(ProgramStop.class, remaining);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }
}
