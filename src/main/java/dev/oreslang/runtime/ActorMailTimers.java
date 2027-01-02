package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

/** Per-incarnation timer ownership. Only the actor consumes a delivery.
 * Each alarm owns at most one outstanding mailbox entry, even on overload. */
final class ActorMailTimers {
    interface Clock {
        long arm(long nanos, Runnable action);
        void cancel(long handle);
    }

    static final Clock MONOTONIC = new Clock() {
        public long arm(long nanos, Runnable action) {
            return MonotonicTimerDriver.shared().armAfter(nanos, action);
        }
        public void cancel(long handle) { MonotonicTimerDriver.shared().cancel(handle); }
    };

    static final class Alarm {
        final long id;
        final Object key, payload;
        final long interval;
        final boolean repeating;
        long handle;
        OresFuture.RuntimeWaiterRegistration<?> registration;
        void retire(Clock clock) {
            if (registration != null) registration.detach();
            if (handle != 0) clock.cancel(handle);
        }
        Alarm(long id, Object key, long interval, Object payload, boolean repeating) {
            this.id = id;
            this.key = key;
            this.interval = interval;
            this.payload = payload;
            this.repeating = repeating;
        }
    }

    private static final int MAX_TIMERS = 64;
    private static final Object INACTIVITY = new Object();
    private final Clock clock;
    private final Executor dispatcher;
    private final Predicate<Alarm> publish;
    private final Map<Object, Alarm> alarms = new HashMap<>();
    private long last;
    private boolean closed;

    ActorMailTimers(Clock clock, Executor dispatcher, Predicate<Alarm> publish) {
        this(clock, dispatcher, publish, 0);
    }

    ActorMailTimers(Clock clock, Executor dispatcher, Predicate<Alarm> publish, long last) {
        this.last = last;
        this.clock = clock;
        this.dispatcher = dispatcher;
        this.publish = publish;
    }

    synchronized long schedule(String name, long delayMs, Object payload, boolean repeating, boolean idle) {
        if (closed) throw new IllegalStateException("retired timer owner");
        if (delayMs < 0 || delayMs > Integer.MAX_VALUE || ((idle || repeating) && delayMs == 0))
            throw new IllegalArgumentException("invalid actor timer delay");
        if (name != null && (name.isEmpty() || name.length() > 128))
            throw new IllegalArgumentException("invalid actor timer name");
        if (!(payload instanceof Long || payload instanceof Boolean || payload instanceof String s && s.length() <= 1024))
            throw new IllegalArgumentException("actor timer requires bounded scalar mail");
        long id = Math.incrementExact(last);
        Object key = idle ? INACTIVITY : name != null ? name : Long.valueOf(id);
        if (alarms.size() >= MAX_TIMERS && !alarms.containsKey(key))
            throw new RejectedExecutionException("actor timer quota exhausted");
        var alarm = new Alarm(id, key, delayMs * 1_000_000L, payload, repeating);
        install(alarm);
        last = id;
        return id;
    }

    synchronized long pipe(OresFuture<?> source, long success, long failure) {
        if (closed || alarms.size() >= MAX_TIMERS)
            throw new RejectedExecutionException("actor completion quota exhausted");
        long id = Math.incrementExact(last);
        var pending = new Alarm(id, id, 0, success, false);
        alarms.put(id, pending);
        last = id;
        try {
            pending.registration = source.whenCompleteRuntimeCancellable((ignored, error) -> {
                var ready = new Alarm(id, id, 0, error == null ? success : failure, false);
                synchronized (this) {
                    if (!alarms.replace(id, pending, ready)) return;
                }
                wake(ready);
            });
        } catch (RuntimeException refused) {
            alarms.remove(id, pending);
            throw refused;
        }
        return id;
    }

    private void install(Alarm alarm) {
        // Register first. Failed replacement leaves the previous timer live.
        alarm.handle = clock.arm(alarm.interval, () -> wake(alarm));
        var old = alarms.put(alarm.key, alarm);
        if (old != null && old.handle != 0) clock.cancel(old.handle);
    }

    synchronized boolean live(Alarm alarm) { return alarms.get(alarm.key) == alarm; }

    synchronized boolean cancel(Object key) {
        Alarm alarm = alarms.get(key);
        if (alarm == null && key instanceof Long id)
            alarm = alarms.values().stream().filter(a -> a.id == id).findFirst().orElse(null);
        if (alarm == null) return false;
        alarms.remove(alarm.key);
        alarm.retire(clock);
        return true;
    }

    private void wake(Alarm alarm) {
        synchronized (this) {
            if (alarms.get(alarm.key) != alarm) return;
            alarm.handle = 0;
        }
        try { dispatcher.execute(() -> deliver(alarm)); }
        catch (RejectedExecutionException stopped) {
            synchronized (this) { alarms.remove(alarm.key, alarm); }
        }
    }

    private void deliver(Alarm alarm) {
        synchronized (this) {
            if (alarms.get(alarm.key) != alarm) return;
        }
        // Never enter runtime publication under the timer lock.
        try {
            if (publish.test(alarm)) return;
        } catch (RuntimeException refused) {
            synchronized (this) { alarms.remove(alarm.key, alarm); }
            throw refused;
        }
        synchronized (this) {
            if (alarms.get(alarm.key) != alarm) return;
            try { alarm.handle = clock.arm(1_000_000L, () -> wake(alarm)); }
            catch (RejectedExecutionException full) { alarms.remove(alarm.key, alarm); throw full; }
        }
    }

    /** Check identity again at dequeue. A replacement can fence queued mail. */
    synchronized boolean begin(Alarm alarm) {
        if (closed) return alarm == null;
        if (alarm != null) {
            if (!alarms.remove(alarm.key, alarm)) return false;
            if (alarm.repeating) install(new Alarm(alarm.id, alarm.key, alarm.interval, alarm.payload, true));
        }
        var idle = alarms.get(INACTIVITY);
        if (idle != null) install(new Alarm(idle.id, idle.key, idle.interval, idle.payload, false));
        return true;
    }

    synchronized void close() {
        closed = true;
        for (Alarm alarm : alarms.values()) alarm.retire(clock);
        alarms.clear();
    }
}
