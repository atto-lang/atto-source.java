package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The threads that a program starts with {@code thread.create(f, x).run()}
 * (atto-spec chapter 30). Each is an operating system thread of its own. It is
 * no carrier, so it has no scheduler, and it gets nothing of the code that
 * starts it.
 */
public final class NativeThreads {
    /** How many may run at once. Without it a program may start none. */
    public static final String LIMIT_PROPERTY = "ores.runtime.threads";
    public static final String LIMIT_VARIABLE = "ATTO_THREADS";
    public static final int MAX_LIMIT = 1024;
    static final long MIN_STACK = 256L * 1024, MAX_STACK = 1024L * 1024 * 1024, DEFAULT_STACK = 8L * 1024 * 1024;
    /**
     * A program chooses a stack for compiled code. The interpreter needs far more
     * for one call, so a size gives this many calls and the host stack they take.
     */
    private static final long STACK_BYTES_PER_CALL = 512, MAX_CALLS = 1L << 17;
    private static final ThreadLocal<Boolean> ON_GUEST_THREAD = new ThreadLocal<>();

    private final int limit;
    /** Runs a body inside the language context. */
    private final java.util.function.Consumer<Runnable> entered;
    /** Is the context being cancelled? It waits for all threads before it is closed. */
    private final java.util.function.BooleanSupplier cancelled;
    private final Set<Thread> running = new HashSet<>();
    /** The size of {@code running}, so that a program without threads pays one read per checkpoint. */
    private volatile int started;
    private volatile boolean closed;

    NativeThreads(int limit, java.util.function.Consumer<Runnable> entered,
            java.util.function.BooleanSupplier cancelled) {
        this.limit = limit;
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled");
        this.entered = Objects.requireNonNull(entered, "entered");
    }

    static int configuredLimit() {
        String value = System.getProperty(LIMIT_PROPERTY);
        String source = LIMIT_PROPERTY;
        if (value == null) {
            value = System.getenv(LIMIT_VARIABLE);
            source = LIMIT_VARIABLE;
        }
        if (value == null || value.isBlank()) return 0;
        try {
            int limit = Integer.parseInt(value.trim());
            if (limit >= 0 && limit <= MAX_LIMIT) return limit;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new IllegalArgumentException(source + " must be an integer in [0," + MAX_LIMIT + "]: " + value);
    }

    public static boolean onGuestThread() { return ON_GUEST_THREAD.get() != null; }

    /** An error that a program can catch, and whose message it can read. */
    public static RuntimeException error(String message) {
        return new IllegalStateException(message);
    }

    /** A thread has no scheduler, so nothing that runs later can be started from it. */
    public static void refuseOnGuestThread(String what) {
        if (onGuestThread()) throw new IllegalStateException("a native thread cannot start " + what);
    }

    /** A running guest thread stops here once its context is closing. */
    void checkpoint() {
        if (started != 0 && onGuestThread() && (closed || cancelled.getAsBoolean()))
            throw new java.util.concurrent.CancellationException("the program has ended");
    }

    /**
     * Starts a thread and gives the future of its result. {@code failure} turns
     * what the work threw into what the code that joins is told.
     *
     * @param stackSize bytes, or null for the default
     */
    public OresFuture<Object> start(
            Supplier<Object> work, String name, Long stackSize,
            java.util.function.Function<Throwable, RuntimeException> failure) {
        if (name != null) {
            int bytes = name.getBytes(StandardCharsets.UTF_8).length;
            if (bytes < 1 || bytes > 15 || name.indexOf('\0') >= 0)
                throw error("a thread's name has 1 to 15 bytes");
        }
        long stack = stackSize == null ? DEFAULT_STACK : stackSize;
        if (stack < MIN_STACK || stack > MAX_STACK)
            throw error("a thread's stack has 256 KiB to 1 GiB");
        int calls = (int) Math.min(MAX_CALLS, stack / STACK_BYTES_PER_CALL);
        long hostStack = calls * (long) LogicalStackQuota.HOST_BYTES_PER_GUEST_FRAME
                + LogicalStackQuota.MAX_HOST_RESERVE_BYTES;
        OresFuture<Object> result = new OresFuture<>();
        Runnable body = LogicalStackQuota.carrierBody(hostStack, () -> {
            Runnable[] tell = new Runnable[1];
            ON_GUEST_THREAD.set(Boolean.TRUE);
            try {
                entered.accept(() -> {
                    try (LogicalStackQuota.Segment ignored = LogicalStackQuota.enter("native thread", calls)) {
                        Object value = work.get();
                        tell[0] = () -> result.completeFromRuntime(value);
                    } catch (RuntimeException | StackOverflowError thrown) {
                        if (Boolean.getBoolean("atto.debug.stack")) thrown.printStackTrace();
                        RuntimeException told = failure.apply(thrown);
                        tell[0] = () -> result.failFromRuntime(told);
                    }
                });
            } catch (Throwable outside) {
                // The context refused the thread, or a fatal error ended it.
                tell[0] = () -> result.failFromRuntime(new IllegalStateException("the thread could not run", outside));
            } finally {
                ON_GUEST_THREAD.remove();
                // There is room for another thread before anyone learns the result.
                synchronized (running) {
                    running.remove(Thread.currentThread());
                    started = running.size();
                    running.notifyAll();
                }
            }
            tell[0].run();
        });
        Thread thread = Thread.ofPlatform().daemon().name(name == null ? "thread" : name)
                .stackSize(hostStack).inheritInheritableThreadLocals(false).unstarted(body);
        synchronized (running) {
            if (closed) throw error("the program has ended");
            if (running.size() >= limit)
                throw error("thread limit reached: the program may run " + limit
                        + " at once, see --threads");
            running.add(thread);
            started = running.size();
        }
        try {
            thread.start();
        } catch (OutOfMemoryError refused) {
            // What the JVM throws if the operating system has no thread for it.
            synchronized (running) {
                running.remove(thread);
                started = running.size();
                running.notifyAll();
            }
            throw error("start a thread: " + refused.getMessage());
        }
        return result;
    }

    /** A program ends after its threads, unless the process was told to stop. */
    void awaitIdle() throws InterruptedException {
        synchronized (running) {
            while (!running.isEmpty() && !stopping) running.wait();
        }
    }

    private boolean stopping; // guarded by running

    void stopWaiting() {
        synchronized (running) {
            stopping = true;
            running.notifyAll();
        }
    }

    /** Ends the threads at their next checkpoint. False if one is still there after the timeout. */
    boolean close(long timeoutNanos) {
        long deadline = System.nanoTime() + timeoutNanos;
        boolean interrupted = false;
        try {
            synchronized (running) {
                closed = true;
                while (!running.isEmpty()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return false;
                    try {
                        TimeUnit.NANOSECONDS.timedWait(running, left);
                    } catch (InterruptedException again) {
                        interrupted = true;
                    }
                }
                return true;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
