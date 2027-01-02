package dev.oreslang.runtime;

import java.time.Duration;
import java.util.List;

/**
 * A store that several processes use at once, and that also says which of them
 * runs each shard of an actor type.
 *
 * <p>A process that does not call {@link #share} for the time of its lease counts
 * as dead, and the others get its shards. It may be alive, and slow. So the lease
 * protects nothing: that is what the epochs are for. Every shared activation binds the key
 * epoch to a shard claim. Each write checks both epochs in its transaction.</p>
 */
public interface SharedDurableActorStore extends DurableActorStore {
    /** One process's hold on a shard. Every new hold of the shard has a greater epoch. */
    record ShardClaim(String process, int shard, long epoch) { }

    /**
     * @param claims    the shards this process has now
     * @param surplus   those of them that it should give back, because another process has too few
     * @param tooFew    this process should have more, but the others still hold them
     */
    record Shares(List<ShardClaim> claims, List<Integer> surplus, boolean tooFew) { }

    /** @param last the number of the last message that was found, to go on after */
    record Arrived(long last, List<String> keys) { }

    /**
     * Say that this process is alive, give back shards, and take free ones up to its
     * part. Each process gets the same number, or one more. The time is the store's.
     *
     * @param process different for each start of a process
     * @throws IllegalStateException if a live process has divided the keys into another number of shards
     */
    Shares share(String tenantId, String workflowId, String runId, String process, int shards, Duration lease, List<Integer> give);

    /** The process ends: the others can have its shards at once. */
    void leave(String tenantId, String workflowId, String runId, String process);

    boolean holds(String tenantId, String workflowId, String runId, ShardClaim claim);

    /** Like the other activate, but fails if another process has got the shard. */
    Activation activate(Address address, ShardClaim claim);

    /** Changes, at least, when another process has written something. It must be cheap. */
    long changes();

    /** The key's messages that have not run, in order. */
    List<Inbound> unread(Address address);

    /** The keys that got a message after the one with this number that has not run. */
    Arrived arrived(String tenantId, String workflowId, String runId, long after);

    /** The keys with a message that has not run or an output that was not acknowledged. */
    List<String> unfinished(String tenantId, String workflowId, String runId);
}
