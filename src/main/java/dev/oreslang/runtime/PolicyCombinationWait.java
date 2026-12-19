package dev.oreslang.runtime;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Trusted, owner-pumped combination activation. No per-arm task or timer
 * thread: uses the existing shared monotonic timer driver and coordinator.
 * A readiness receipt authorizes nothing; only the next owner scan consumes.
 * The scheduler must still supply exact logical actor/STOP authority.
 */
final class PolicyCombinationWait implements AutoCloseable {
    record Step(ChannelRuntime.PolicyCombinationProbe.Outcome outcome, OresFuture<Void> readiness) {}
    private final ChannelRuntime.PolicyCombinationProbe probe;
    private final OresTimers timers;
    private final ActorRuntime.CombinationTurnAuthority authority;
    private final long origin = System.nanoTime();
    private final AtomicBoolean busy = new AtomicBoolean();
    private OresFuture<Void> pending;
    private boolean closed;

    PolicyCombinationWait(List<ChannelRuntime.ReadChannel<Long>> channels, int quorum,
            ReadyPolicyState.Config config, int capacity, OresTimers timers) {
        this(channels, quorum, config, capacity, timers, null);
    }

    PolicyCombinationWait(List<ChannelRuntime.ReadChannel<Long>> channels, int quorum,
            ReadyPolicyState.Config config, int capacity, OresTimers timers,
            ActorRuntime.CombinationTurnAuthority authority) {
        this.authority = authority;
        this.timers = Objects.requireNonNull(timers);
        this.probe = new ChannelRuntime.PolicyCombinationProbe(channels, quorum, config, capacity, true);
    }

    private long now() {
        long elapsed = System.nanoTime() - origin;
        if (elapsed < 0) throw new IllegalStateException("combination monotonic epoch exhausted");
        return elapsed;
    }

    private void enter() {
        if (!busy.compareAndSet(false,true)) throw new IllegalStateException("combination wait requires serialized owner");
    }

    /** May be called only by the trusted serialized owner. A MISS retains
     * exactly one advisory receipt; readiness may settle before return. */
    Step pump() {
        enter();
        try {
            if (closed) throw new IllegalStateException("combination wait closed");
            if (pending != null) {
                var old = pending;
                pending = null;
                if (old.isDone()) old.join(); // failure/cancellation is never a successful wake
                else old.cancel(false);
            }
            var result = probe.tryRead(now(), authority);
            if (result.kind() != ChannelRuntime.PolicyCombinationProbe.Kind.MISS)
                return new Step(result,null);
            // A policy-blocked scan cannot consume until its deadline. Wait
            // only for the existing timer, not a perpetually-ready channel.
            pending = result.nextTick() >= 0
                ? timers.afterNanos(Math.max(0,result.nextTick()-now()))
                : probe.awaitReadiness();
            return new Step(result,pending);
        } finally { busy.set(false); }
    }

    @Override public void close() {
        enter();
        try {
            if (closed) return;
            closed = true;
            var old = pending;
            pending = null;
            if (old != null) old.cancel(false);
        } finally { busy.set(false); }
    }
}
