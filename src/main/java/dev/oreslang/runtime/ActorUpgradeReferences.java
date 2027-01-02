package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The actor references that one live upgrade moves from the old state to the new.
 *
 * <p>A checkpoint is plain bytes, and bytes must never give access to an actor.
 * It therefore holds only a position in this table. The runtime makes one table
 * per upgrade, hands it to the two versions of the actor, and forgets it. A
 * checkpoint that is stored or sent elsewhere has no table, so its references
 * cannot be read, and writing them is refused.</p>
 */
public final class ActorUpgradeReferences {
    private final List<ActorRuntime.ActorRef<?>> references = new ArrayList<>();

    ActorUpgradeReferences() { }

    public int add(ActorRuntime.ActorRef<?> reference) {
        references.add(Objects.requireNonNull(reference, "reference"));
        return references.size() - 1;
    }

    public ActorRuntime.ActorRef<?> get(int position) {
        if (position < 0 || position >= references.size()) {
            throw new SecurityException("actor checkpoint names a reference that this upgrade does not move");
        }
        return references.get(position);
    }

    public boolean isEmpty() { return references.isEmpty(); }
}
