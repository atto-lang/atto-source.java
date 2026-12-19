package dev.oreslang.runtime;

import java.util.Objects;

/**
 * Trusted-host composition of the actual epoch gate and logical mailbox.
 * Only this coordinator owns its two primitives: all observations and
 * mutations go through the same monitor. No guest access, physical actor
 * handoff, migration, durable receipt or scheduler integration is implied.
 * An unexpected failure during commit quarantines the coordinator rather
 * than resuming either route. Recovery of quarantined state is not defined.
 */
final class ActorDeploymentCoordinatorV1 {
    record Publication(long actorId, long epoch, ActorUpgradeEpochGate.Image image,
                       long completedThrough) {}
    private final ActorUpgradeEpochGate gate;
    private final LogicalActorProxyMailboxV1 mailbox;
    private Publication committed;
    private Preparation pending;
    private boolean quarantined;

    ActorDeploymentCoordinatorV1(long actorId, ActorUpgradeEpochGate.Image initial,
                                int messages, int messageBytes, long bytes) {
        gate = new ActorUpgradeEpochGate(actorId, initial);
        mailbox = new LogicalActorProxyMailboxV1(messages, messageBytes, bytes);
        committed = new Publication(actorId, 1, initial, 0);
    }

    final class Preparation {
        private final ActorUpgradeEpochGate.Image image;
        private ActorUpgradeEpochGate.Candidate candidate;
        private LogicalActorProxyMailboxV1.FreezeTicket freeze;
        private Preparation(ActorUpgradeEpochGate.Image image) { this.image = image; }
    }

    final class Pin implements AutoCloseable {
        private ActorUpgradeEpochGate.Lease lease;
        private Pin() {}
        @Override public void close() {
            synchronized (ActorDeploymentCoordinatorV1.this) { lease.close(); }
        }
    }

    final class Delivery {
        private LogicalActorProxyMailboxV1.Envelope envelope;
        private final long epoch;
        private boolean completed;
        private Delivery(long epoch) { this.epoch = epoch; }
        long epoch() { return epoch; }
        long sequence() { return envelope.messageSequence(); }
        byte[] payload() { return envelope.payload(); }
        private ActorDeploymentCoordinatorV1 owner() { return ActorDeploymentCoordinatorV1.this; }
    }

    private void available() {
        if (quarantined) throw new IllegalStateException("deployment coordinator quarantined");
    }

    synchronized Publication publication() {
        available();
        return committed;
    }
    synchronized LogicalActorProxyMailboxV1.Snapshot mailboxSnapshot() {
        available();
        return mailbox.snapshot();
    }
    synchronized Pin pin() {
        available();
        Pin p = new Pin(); // allocate before charging actual gate
        p.lease = gate.pin();
        return p;
    }
    synchronized long admit(byte[] payload) {
        available();
        return mailbox.admit(payload).messageSequence();
    }
    synchronized Delivery dispatch() {
        available();
        Delivery d = new Delivery(committed.epoch());
        d.envelope = mailbox.pollDispatch();
        return d.envelope == null ? null : d;
    }
    synchronized void complete(Delivery d) {
        available();
        if (d == null || d.owner() != this || d.completed || d.epoch != committed.epoch())
            throw new IllegalStateException("foreign, duplicate or stale delivery");
        mailbox.complete(d.sequence());
        d.completed = true;
    }

    synchronized Preparation prepare(long expected, ActorUpgradeEpochGate.Image image) {
        available();
        if (expected != committed.epoch() || pending != null || expected == Long.MAX_VALUE)
            throw new IllegalStateException("stale or exhausted deployment epoch");
        Preparation p = new Preparation(Objects.requireNonNull(image));
        p.candidate = gate.prepare(image); // validates exact schema, wire, capability boundary
        try {
            p.freeze = mailbox.freezeDispatchForUpgrade();
        } catch (RuntimeException | Error failure) {
            // A failed freeze is not proof that it did not mutate. Quarantine
            // on an ambiguous internal failure; never resume a half-frozen pair.
            quarantined = true;
            throw failure;
        }
        pending = p;
        return p;
    }

    private void requirePending(Preparation p) {
        available();
        if (p == null || p != pending) throw new IllegalStateException("stale or foreign preparation");
    }

    synchronized boolean publish(Preparation p) {
        requirePending(p);
        if (gate.livePins() != 0 || !p.freeze.drained()) return false;
        long next = Math.addExact(committed.epoch(), 1);
        var before = mailbox.snapshot();
        if (before.routeEpoch() != committed.epoch() || gate.epoch() != committed.epoch()
                || !before.dispatchFrozen() || !gate.frozen())
            throw new IllegalStateException("publication boundary inconsistent");
        Publication candidate = new Publication(committed.actorId(), next, p.image,
                before.completionWatermark()); // allocate before either commit
        try {
            if (!gate.publish(p.candidate)) throw new IllegalStateException("drain changed");
            p.freeze.commit();
            // No separate externally visible route or code setter. The
            // private primitives cannot be observed outside this monitor.
            committed = candidate;
            pending = null;
            return true;
        } catch (RuntimeException | Error failure) {
            quarantined = true;
            throw failure;
        }
    }

    synchronized void abort(Preparation p) {
        requirePending(p);
        try {
            gate.abort(p.candidate);
            p.freeze.rollback();
            pending = null;
        } catch (RuntimeException | Error failure) {
            quarantined = true;
            throw failure;
        }
    }
}
