package dev.atto.tenancy;

/**
 * What one tenant has used. The first six only grow. After the tenant has ended they are final, and the others are 0.
 *
 * @param turnNanos how long its turns held a thread. This is elapsed time, so it includes waiting for a busy CPU
 * @param actorsTerminated actors that spent their restart budget
 * @param mailLost messages that a restart lost where no caller could be told
 * @param mailAbandoned messages that waited for an actor that was terminated
 * @param committedBytes memory taken from the system at this moment
 * @param usedBytes the part of it that was given to actors
 */
public record TenantUsage(
        long turns, long turnNanos, long actorRestarts, long actorsTerminated, long mailLost, long mailAbandoned,
        long committedBytes, long usedBytes, long liveActors, long waitingMessages) {}
