package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.HashSet;

/**
 * Per-incarnation DATA frames. The owning ActorCell serializes transitions
 * with lifecycleLock. Completed gaps count against the window so a stalled
 * oldest receive cannot accumulate unbounded out-of-order completions.
 */
final class ReceiveFrames<M> {
    private static final class Frame<M> {
        final ActorReceiveAdmission.Permit permit;
        M mail;
        boolean parked;
        boolean accounted;

        Frame(M mail, ActorReceiveAdmission.Permit permit) {
            this.mail = mail;
            this.permit = permit;
        }
    }

    private final HashMap<Long, Frame<M>> live = new HashMap<>();
    private final HashSet<Long> gaps = new HashSet<>();
    private final int limit;
    private int waiting;
    private long next;
    private long processed = -1;
    private Frame<M> current;

    enum Decision { CAPTURE, CANCELLED, TIMED_OUT, TIMER_FAILED, OWNERSHIP_BUSY }

    static final class Busy extends IllegalStateException {
        Busy() { super("checkpoint or upgrade already pending"); }
    }

    /** Detached cancellation handle. Completion only requests an owning-lane turn. */
    static final class Checkpoint {
        private final long start = System.nanoTime();
        private final long budget;
        private final OresFuture<Void> timer;
        private Decision decision;
        private boolean closed;

        private Checkpoint(long timeoutNanos) {
            if (timeoutNanos <= 0) throw new IllegalArgumentException("positive checkpoint budget required");
            budget = timeoutNanos;
            timer = new OresTimers().afterNanos(timeoutNanos);
        }

        void arm(Runnable signal) {
            timer.whenCompleteRuntime((ignored, failure) -> {
                synchronized (this) {
                    if (closed) return;
                    if (decision == null)
                        decision = failure == null ? Decision.TIMED_OUT : Decision.TIMER_FAILED;
                }
                signal.run();
            });
        }

        boolean cancel() {
            synchronized (this) {
                if (closed || decision != null || expired()) return false;
                decision = Decision.CANCELLED;
            }
            timer.cancel(false);
            return true;
        }

        private boolean expired() { return System.nanoTime() - start >= budget; }

        synchronized boolean aborting() { return decision != null || expired(); }

        // Claim at consumption, even when the successful wake was queued earlier.
        private Decision finish() {
            synchronized (this) {
                if (closed) throw new IllegalStateException("checkpoint already retired");
                closed = true;
                if (decision == null) decision = expired() ? Decision.TIMED_OUT : Decision.CAPTURE;
            }
            timer.cancel(false);
            return decision;
        }
    }

    private ActorReceiveAdmission.Wake checkpoint;
    private Checkpoint ticket;
    private java.util.function.Consumer<Decision> freeze;
    private boolean dispatched;

    Checkpoint requestCheckpoint(long generation, long sequence, long timeoutNanos,
                                 java.util.function.Consumer<Decision> capture) {
        java.util.Objects.requireNonNull(capture);
        if (checkpoint != null) throw new Busy();
        var request = new Checkpoint(timeoutNanos);
        try {
            checkpoint = suspend(generation, sequence);
        } catch (RuntimeException | Error ex) {
            request.finish();
            throw ex;
        }
        ticket = request;
        freeze = capture;
        return request;
    }

    ActorReceiveAdmission.Wake pollCheckpoint(Checkpoint expected) {
        return expected == ticket ? pollCheckpoint() : null;
    }

    ActorReceiveAdmission.Wake pollCheckpoint() {
        if (checkpoint == null || dispatched || (live.size() != 1 && !ticket.aborting())) return null;
        dispatched = true;
        return checkpoint;
    }

    Runnable takeCapture(ActorReceiveAdmission.Wake wake) {
        if (checkpoint == null || checkpoint != wake) return null;
        var frame = live.get(wake.sequence);
        if (!dispatched || frame == null || frame.parked || freeze == null)
            throw new IllegalStateException("invalid checkpoint wake");
        var action = freeze;
        var decision = ticket.finish();
        ticket = null;
        freeze = null;
        return () -> action.accept(decision);
    }

    private void clearCheckpoint() {
        if (ticket != null) ticket.finish();
        ticket = null;
        checkpoint = null;
        freeze = null;
        dispatched = false;
    }

    ReceiveFrames(int limit) {
        if (limit <= 0) throw new IllegalArgumentException("invalid DATA frame capacity");
        this.limit = limit;
    }

    int limit() { return limit; }
    boolean available() { return checkpoint == null && live.size() + gaps.size() < limit; }
    boolean empty() { return live.isEmpty() && gaps.isEmpty(); }
    boolean suspended() { return waiting != 0; }
    boolean parked(long sequence) {
        var frame = live.get(sequence);
        return frame != null && frame.parked;
    }
    M mail() { return current == null ? null : current.mail; }

    void enter(long sequence, M mail, ActorReceiveAdmission gate, long incarnation) {
        if (!available() || current != null || sequence != next || sequence == Long.MAX_VALUE)
            throw new IllegalStateException("invalid DATA dispatch");
        var permit = gate.tryEnter(incarnation);
        if (permit == null) throw new IllegalStateException("DATA admission exhausted");
        current = new Frame<>(mail, permit);
        live.put(sequence, current);
        next++;
    }

    ActorReceiveAdmission.Wake suspend(long generation, long sequence) {
        if (current == null || current != live.get(sequence) || current.parked || current.accounted)
            throw new IllegalStateException("no running DATA frame");
        var wake = current.permit.suspend(generation, sequence);
        current.parked = true;
        waiting++;
        return wake;
    }

    void returned(long sequence) {
        if (current == null || current != live.get(sequence))
            throw new IllegalStateException("wrong DATA return");
        // A single-frame source continuation may still inspect currentMail.
        // Reentrant host observers must never inherit a different frame.
        if (!current.parked || limit > 1) current = null;
    }

    boolean claim(ActorReceiveAdmission.Wake wake) {
        var frame = live.get(wake.sequence);
        return frame != null && frame.parked && frame.permit.claim(wake);
    }

    boolean consume(ActorReceiveAdmission.Wake wake) {
        var frame = live.get(wake.sequence);
        if (frame == null || !frame.parked || !frame.permit.consume(wake)) return false;
        frame.parked = false;
        waiting--;
        if (current == frame) current = null;
        return true;
    }

    long account(long sequence) {
        var frame = live.get(sequence);
        if (frame == null || frame.parked || frame == current || frame.accounted || sequence <= processed)
            throw new IllegalStateException("invalid DATA completion");
        frame.accounted = true;
        frame.mail = null;
        if (sequence == processed + 1) {
            processed = sequence;
            while (gaps.remove(processed + 1)) processed++;
        } else {
            gaps.add(sequence);
        }
        return processed;
    }

    void retire(long sequence) {
        var frame = live.get(sequence);
        if (frame == null || !frame.accounted)
            throw new IllegalStateException("unaccounted DATA retirement");
        if (frame.permit.isRetired())
            throw new IllegalStateException("actor receive completed without a live admission permit");
        frame.permit.close();
        live.remove(sequence);
        if (checkpoint != null && checkpoint.sequence == sequence) clearCheckpoint();
    }

    /** Called only after physical quiescence, including STOP cleanup. */
    void retireAll() {
        for (var frame : live.values()) frame.permit.close();
        clearCheckpoint();
        live.clear();
        gaps.clear();
        waiting = 0;
        current = null;
    }
}
