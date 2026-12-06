package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Trusted host policy snapshot retention, not a deployment authority.
 * The existing supervisor owner must build coherent snapshots and supply
 * authentic cleanup acknowledgement. No guest exposure or code-unload claim.
 */
public final class SupervisorMiddlewarePolicySlot<P> {
    private static final class Entry<P> {
        final long generation;
        final P policy;
        int pins;
        Entry(long generation, P policy) { this.generation = generation; this.policy = policy; }
    }
    private final int maxGenerations;
    private final int maxPins;
    private final Map<Long, Entry<P>> retained = new HashMap<>();
    private Entry<P> current;
    private int pins;

    public SupervisorMiddlewarePolicySlot(long initialGeneration, P initial,
            int maxGenerations, int maxPins) {
        if (initialGeneration < 1 || maxGenerations < 1 || maxPins < 1)
            throw new IllegalArgumentException("invalid policy retention bounds");
        this.maxGenerations = maxGenerations;
        this.maxPins = maxPins;
        current = new Entry<>(initialGeneration, Objects.requireNonNull(initial));
        retained.put(initialGeneration, current);
    }

    public synchronized long generation() { return current.generation; }
    public synchronized int retainedGenerations() { return retained.size(); }
    public synchronized int activePins() { return pins; }
    public synchronized boolean retains(long generation) { return retained.containsKey(generation); }

    /** Expected-generation publication. Rejection leaves the slot unchanged. */
    public synchronized boolean publish(long expected, P replacement) {
        Objects.requireNonNull(replacement);
        if (expected != current.generation || expected == Long.MAX_VALUE) return false;
        if (current.pins != 0 && retained.size() == maxGenerations) return false;
        var next = new Entry<>(expected + 1, replacement);
        // Allocate before changing the current entry. No application callbacks under lock.
        retained.put(next.generation, next);
        if (current.pins == 0) retained.remove(current.generation);
        current = next;
        return true;
    }

    /** Pin acquisition and publication share the same linearization lock. */
    public synchronized Lease acquire() {
        if (pins == maxPins) throw new IllegalStateException("policy pin capacity exhausted");
        var lease = new Lease(current);
        current.pins++;
        pins++;
        return lease;
    }

    public final class Lease {
        private Entry<P> entry;
        private final long generation;
        private Lease(Entry<P> entry) { this.entry = entry; this.generation = entry.generation; }
        public long generation() { return generation; }
        public P policy() {
            synchronized (SupervisorMiddlewarePolicySlot.this) {
                if (entry == null) throw new IllegalStateException("policy lease released");
                return entry.policy;
            }
        }
        /** Only the trusted cleanup owner may call this, after actual cleanup.
         * Logical settlement, observer cancellation and timeout are insufficient.
         * Dropping this slot's reference is not proof of physical code reclamation.
         */
        public void releaseAfterCleanup() {
            synchronized (SupervisorMiddlewarePolicySlot.this) {
                if (entry == null) throw new IllegalStateException("policy lease already released");
                entry.pins--;
                pins--;
                if (entry != current && entry.pins == 0) retained.remove(entry.generation);
                entry = null; // A released lease must not itself retain the old policy.
            }
        }
    }
}
