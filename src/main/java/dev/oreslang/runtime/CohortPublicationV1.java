package dev.oreslang.runtime;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Fixed-roster publication primitive. A reader captures one immutable view.
 * Does not authenticate runtime resources or commit the restart circuit.
 * All preparation allocations precede the single reference CAS. */
final class CohortPublicationV1 {
    record Entry(long generation, Object actor, Object control, Object output) {
        Entry {
            if (generation <= 0) throw new IllegalArgumentException("invalid generation");
            boolean absent = actor == null && control == null && output == null;
            boolean present = actor != null && control != null && output != null;
            if (!absent && !present) throw new IllegalArgumentException("partial binding");
        }
        boolean retired() { return actor == null; }
    }

    record View(List<Entry> entries) {
        View { entries = List.copyOf(entries); }
    }

    static final class Prepared {
        private final CohortPublicationV1 owner;
        private final long episode;
        private final View before;
        private final View after;
        private final CohortStagingClaimV1<?> claim;
        private final Object reservation;
        private Prepared(CohortPublicationV1 owner, long episode, View before, View after,
                CohortStagingClaimV1<?> claim, Object reservation) {
            this.owner = owner;
            this.episode = episode;
            this.before = before;
            this.after = after;
            this.claim = claim;
            this.reservation = reservation;
        }
    }

    private final AtomicReference<View> current;
    CohortPublicationV1(List<Entry> initial) {
        View view = new View(initial);
        if (view.entries().isEmpty() || view.entries().size() > 4096)
            throw new IllegalArgumentException("invalid roster width");
        requireDistinctBindings(view.entries());
        current = new AtomicReference<>(view);
    }

    View snapshot() { return current.get(); }

    Prepared prepare(long episode, int first, long[] oldGenerations, List<Entry> replacements) {
        return prepareInternal(episode, first, oldGenerations, replacements, null, null);
    }

    /** Host-reference reservation with immutable predecessor and replacement rosters.
     * Actual runtime cells must supply authenticated CONTROL bindings before they
     * can participate in this publication primitive. */
    static final class BoundReservation extends CohortStagingClaimV1.Reservation {
        private final int first;
        private final long[] old;
        private final List<Entry> replacements;
        BoundReservation(long episode, int first, long[] old, List<Entry> replacements) {
            super(episode);
            this.first = first;
            this.old = Objects.requireNonNull(old).clone();
            this.replacements = List.copyOf(replacements);
            if (first < 0 || this.old.length == 0 || this.old.length > 4096
                    || this.old.length != this.replacements.size())
                throw new IllegalArgumentException("invalid bound roster");
            for (int i = 0; i < this.old.length; ++i) {
                Entry e = this.replacements.get(i);
                if (this.old[i] <= 0 || e.retired() || e.generation() <= this.old[i])
                    throw new IllegalArgumentException("invalid bound generation");
            }
            requireDistinctBindings(this.replacements);
        }
    }

    /** No caller-provided replacement roster or predecessor span at preparation. */
    Prepared prepareStaged(long episode, CohortStagingClaimV1<?> claim, Object reservation) {
        Objects.requireNonNull(claim, "claim");
        synchronized (claim) {
            if (!(reservation instanceof BoundReservation bound)
                    || !claim.ownsStaged(episode, reservation))
                throw new IllegalStateException("no matching bound staged ownership");
            return prepareInternal(episode, bound.first, bound.old, bound.replacements, claim, reservation);
        }
    }

    private Prepared prepareInternal(long episode, int first, long[] oldGenerations,
            List<Entry> replacements, CohortStagingClaimV1<?> claim, Object reservation) {
        if (episode <= 0) throw new IllegalArgumentException("invalid episode");
        long[] old = Objects.requireNonNull(oldGenerations).clone();
        List<Entry> next = List.copyOf(replacements);
        View before = current.get();
        int size = before.entries().size();
        if (first < 0 || first >= size || old.length == 0 || old.length > size - first
                || next.size() != old.length)
            throw new IllegalArgumentException("invalid publication span");
        var entries = new java.util.ArrayList<>(before.entries());
        for (int i = 0; i < old.length; ++i) {
            Entry previous = entries.get(first + i);
            Entry replacement = next.get(i);
            if (!previous.retired() || previous.generation() != old[i]
                    || replacement.retired() || replacement.generation() <= old[i])
                throw new IllegalStateException("invalid replacement generation or binding");
            entries.set(first + i, replacement);
        }
        requireDistinctBindings(entries);
        return new Prepared(this, episode, before, new View(entries), claim, reservation);
    }

    // Identity comparison prevents a foreign or stale prepared view from
    // replacing current bindings. No fallible allocation or callback here.
    boolean commit(Prepared prepared, long episode) {
        return prepared != null && prepared.claim == null && prepared.owner == this
                && prepared.episode == episode && current.compareAndSet(prepared.before, prepared.after);
    }

    /** Dispose and commit compete on the same claim monitor. A failed CAS
     * leaves the reservation staged for cleanup. A successful CAS consumes
     * its claim before another ownership operation can acquire the monitor.
     * Registry readers use immutable views; no guest callback runs here. */
    boolean commitStaged(Prepared prepared, long episode, CohortStagingClaimV1<?> claim) {
        if (prepared == null || claim == null || prepared.claim != claim
                || prepared.owner != this || prepared.episode != episode) return false;
        return claim.commitPublication(episode, prepared.reservation,
                current, prepared.before, prepared.after);
    }

    private static void requireDistinctBindings(List<Entry> entries) {
        var actors = new IdentityHashMap<Object, Boolean>();
        var controls = new IdentityHashMap<Object, Boolean>();
        var outputs = new IdentityHashMap<Object, Boolean>();
        for (Entry entry : entries) {
            if (entry.retired()) continue;
            if (actors.put(entry.actor(), Boolean.TRUE) != null
                    || controls.put(entry.control(), Boolean.TRUE) != null
                    || outputs.put(entry.output(), Boolean.TRUE) != null)
                throw new IllegalArgumentException("duplicate live binding identity");
        }
    }
}
