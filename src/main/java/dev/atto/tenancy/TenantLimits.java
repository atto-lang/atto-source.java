package dev.atto.tenancy;

/**
 * What one tenant may use. Start from {@link TenantVmHost#defaultLimits}. A tenant at a limit gets the status that is named
 * with it. Zero is refused, except where it has a meaning below.
 *
 * @param heapBytes memory of all its actors: {@link TenantVmStatus#HEAP_BUDGET}
 * @param maxQueuedBytes memory of this process that its waiting messages may hold: {@link TenantVmStatus#BUSY}
 * @param cpuBudgetMs turn time over its whole life, 0 for no limit. Then it ends, with {@link TenantVmEnd#CPU_BUDGET}
 * @param maxActors alive at once: {@link TenantVmStatus#ACTOR_QUOTA}
 * @param mailboxCapacity messages that wait for one actor: {@link TenantVmStatus#MAILBOX_FULL}
 * @param maxInflight messages that wait in the whole tenant: {@link TenantVmStatus#BUSY}
 * @param maxParallelTurns threads that it can hold at once. More turns wait
 * @param maxPayloadBytes one message: {@link TenantVmStatus#PAYLOAD_TOO_LARGE}
 * @param maxReplyBytes one reply: {@link TenantVmStatus#REPLY_TOO_LARGE}
 * @param turnDeadlineMs CPU time of one turn
 * @param restartBudget restarts of one actor within the window, 0 for none. Then it ends: {@link TenantVmStatus#ACTOR_TERMINATED}
 * @param restartBackoffMs the wait before its next turn, which doubles with each failure in the window. 0 for none
 * @param actorStackBytes stack of one turn, so that an actor runs out at the same depth on every host. Then the turn fails and the
 *        actor restarts. Calls into the host are included and reserve 256 KiB. From 320 KiB to somewhat less than 8 MiB, or 0
 *        for all that a thread has
 */
public record TenantLimits(
        long heapBytes, long maxQueuedBytes, long cpuBudgetMs, int maxActors, int mailboxCapacity, int maxInflight, int maxParallelTurns,
        int maxPayloadBytes, int maxReplyBytes, int turnDeadlineMs, int restartBudget, int restartWindowMs, int restartBackoffMs,
        int actorStackBytes) {
    public TenantLimits {
        // The core reads these as unsigned, so a negative one would become a huge one. The sign bit survives the OR.
        if ((heapBytes | maxQueuedBytes | cpuBudgetMs) < 0
                || (maxActors | mailboxCapacity | maxInflight | maxParallelTurns | maxPayloadBytes | maxReplyBytes | turnDeadlineMs
                        | restartBudget | restartWindowMs | restartBackoffMs | actorStackBytes) < 0)
            throw new IllegalArgumentException("negative limit");
    }

    public TenantLimits withHeapBytes(long value) {
        return new TenantLimits(value, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxQueuedBytes(long value) {
        return new TenantLimits(heapBytes, value, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withCpuBudgetMs(long value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, value, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxActors(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, value, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMailboxCapacity(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, value, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxInflight(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, value, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxParallelTurns(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, value, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxPayloadBytes(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, value, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withMaxReplyBytes(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, value, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withTurnDeadlineMs(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, value, restartBudget, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withRestartBudget(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, value, restartWindowMs, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withRestartWindowMs(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, value, restartBackoffMs, actorStackBytes);
    }
    public TenantLimits withRestartBackoffMs(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, value, actorStackBytes);
    }
    public TenantLimits withActorStackBytes(int value) {
        return new TenantLimits(heapBytes, maxQueuedBytes, cpuBudgetMs, maxActors, mailboxCapacity, maxInflight, maxParallelTurns, maxPayloadBytes, maxReplyBytes, turnDeadlineMs, restartBudget, restartWindowMs, restartBackoffMs, value);
    }
}
