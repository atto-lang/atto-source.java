package dev.oreslang.runtime;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A hot-upgrade plan for one actor incarnation (spec chapter 27, section 3).
 *
 * <p>Upgrading keeps the incarnation: its ActorId, ActorRefs, supervisor and
 * group memberships. It replaces the actor's code generation {@code N} with
 * {@code N+1}:</p>
 * <ol>
 *   <li><b>Old mail.</b> Generation N handles the queued mail that N+1 cannot
 *       read, and everything in front of it, in order (rule 19). From the
 *       request on, a send is refused with a typed {@link ActorRuntime.SendError}
 *       unless both generations can read the message.</li>
 *   <li><b>Freeze.</b> Generation N takes no more user mail; mail keeps queueing.</li>
 *   <li><b>Drain.</b> Every generation-N invocation finishes on generation N:
 *       queued continuations, owned pending Futures, source tasks and a
 *       suspended receive. Nothing is migrated off a running stack. A
 *       continuation target captured under generation N is refused afterwards,
 *       so old code never runs against the new state.</li>
 *   <li><b>Switch.</b> On the actor's own turn, with nothing of generation N in
 *       flight: either {@link #sameSchema rebind} (the heap is kept, offsets
 *       stay valid) or {@link #migrating migrate}, which reads the old heap and
 *       writes a fresh one. Behavior, heap and code generation are installed
 *       together; the old heap is then scrubbed and retired.</li>
 *   <li><b>Queued mail.</b> The mail behind the last old message runs on
 *       generation N+1. A compiled actor compares messages by their declared
 *       type, and an enum message by its variant; a host Behavior declares
 *       what N+1 reads with {@link #admitsQueued}.</li>
 * </ol>
 *
 * <p>One deadline covers the old mail and the drain.
 * Rollback: if it is missed, or the rebind/migration
 * throws, generation N and its unchanged heap stay installed, a fresh heap is
 * scrubbed and retired, and admission resumes. Waiting never blocks a carrier.</p>
 */
public final class ActorUpgrade<M> {

    /** What a missed drain deadline does (spec ch. 27 rule 12). */
    public enum DeadlinePolicy {
        /** Abandon the upgrade: generation N stays installed, with all its mail, and admission resumes. */
        ROLL_BACK,
        /**
         * Cancel generation N's outstanding owned Futures. Their continuations
         * still run on N and observe the cancellation, so cleanup runs; then the
         * switch proceeds. If N still has not drained after a second deadline,
         * the upgrade rolls back. Old mail that is left when the first deadline
         * expires is lost if the switch happens: it is counted in
         * {@link Result#rejectedMail} and handed to {@link #on_rejected}.
         */
        CANCEL
    }

    public enum Outcome {
        /** Generation N+1 is installed. */
        COMMITTED,
        /** Generation N did not drain before the deadline; N stays installed. */
        ROLLED_BACK_DRAIN_TIMEOUT,
        /** The rebind or migration failed; N and its heap stay installed. */
        ROLLED_BACK_MIGRATION_FAILED,
        /** The incarnation terminated before the upgrade finished. */
        ABORTED_ACTOR_TERMINATED
    }

    /**
     * @param codeGeneration the generation installed when the upgrade settled
     * @param rejectedMail   old mail lost to {@link DeadlinePolicy#CANCEL}; otherwise 0
     * @param heapMigrated   whether a fresh heap replaced the old one
     * @param failureType    the failure's class name for a migration rollback, else empty
     */
    public record Result(Outcome outcome, long codeGeneration, long rejectedMail,
                         boolean heapMigrated, String failureType) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(failureType, "failureType");
        }
    }

    /** Same state schema: build generation N+1 over the kept heap. */
    @FunctionalInterface
    public interface Rebind<M> {
        ActorRuntime.Behavior<M> rebind(ActorRuntime.Behavior<M> previous,
                                        ActorRuntime.ActorContext<M> context) throws Exception;
    }

    /**
     * Changed state schema: read {@code oldHeap}, write {@code newHeap}, and
     * return generation N+1. Must be total and bounded, and must not perform
     * I/O or retain {@code oldHeap}, which is retired after the switch.
     */
    @FunctionalInterface
    public interface Migrate<M> {
        ActorRuntime.Behavior<M> migrate(ActorRuntime.Behavior<M> previous,
                                         ActorNativeArena oldHeap,
                                         ActorNativeArena newHeap,
                                         ActorRuntime.ActorContext<M> context) throws Exception;
    }

    static final Duration DEFAULT_DRAIN_DEADLINE = Duration.ofSeconds(5);
    /** The plan says nothing about mail. Compared by identity. */
    static final Predicate<Object> ADMITS_ALL = message -> true;

    final Rebind<M> rebind;
    final Migrate<M> migrate;
    /** Source actors only: generation N+1's executor, restored from a checkpoint. */
    final ActorRuntime.ActorCodeExecutor sourceCandidate;
    final Predicate<? super M> admitsQueued;
    final Consumer<ActorRuntime.ActorInboxMail<M>> on_rejected;
    /** All queued mail goes to {@link #on_rejected}, because the actor is moving elsewhere. */
    final boolean handsOverMail;
    final Duration drainDeadline;
    final DeadlinePolicy deadlinePolicy;

    private ActorUpgrade(Rebind<M> rebind, Migrate<M> migrate,
                         ActorRuntime.ActorCodeExecutor sourceCandidate,
                         Predicate<? super M> admitsQueued,
                         Consumer<ActorRuntime.ActorInboxMail<M>> on_rejected, boolean handsOverMail,
                         Duration drainDeadline, DeadlinePolicy deadlinePolicy) {
        this.handsOverMail = handsOverMail;
        this.deadlinePolicy = Objects.requireNonNull(deadlinePolicy, "deadlinePolicy");
        this.rebind = rebind;
        this.migrate = migrate;
        this.sourceCandidate = sourceCandidate;
        this.admitsQueued = Objects.requireNonNull(admitsQueued, "admitsQueued");
        this.on_rejected = Objects.requireNonNull(on_rejected, "on_rejected");
        this.drainDeadline = Objects.requireNonNull(drainDeadline, "drainDeadline");
        if (drainDeadline.isNegative() || drainDeadline.isZero()) {
            throw new IllegalArgumentException("drain deadline must be positive");
        }
    }

    public static <M> ActorUpgrade<M> sameSchema(Rebind<M> rebind) {
        return new ActorUpgrade<>(Objects.requireNonNull(rebind, "rebind"), null, null,
                ADMITS_ALL, mail -> { }, false, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK);
    }

    public static <M> ActorUpgrade<M> migrating(Migrate<M> migrate) {
        return new ActorUpgrade<>(null, Objects.requireNonNull(migrate, "migrate"), null,
                ADMITS_ALL, mail -> { }, false, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK);
    }

    /**
     * Compiled source actor upgrade. On the actor's own turn, with generation N
     * drained, the current executor checkpoints the actor-owned state and
     * {@code candidate} restores it as generation N+1. Executor, code image
     * and state are then published together; the actor's identity, refs,
     * supervisor and mailbox are kept.
     *
     * <p>The candidate must declare the same CONTROL (supervisor) contract as
     * generation N, and a state schema that N's state can migrate to. Its
     * message type may differ if both versions can compare messages one by one
     * ({@link ActorRuntime.ActorCodeExecutor#messageContract}). A mismatch is
     * refused before the freeze, and any snapshot/restore failure rolls back
     * with generation N untouched.</p>
     */
    public static ActorUpgrade<Object> sourceCheckpoint(ActorRuntime.ActorCodeExecutor candidate) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(candidate.codeImage(), "candidate code image");
        return new ActorUpgrade<>(null, null, candidate,
                ADMITS_ALL, mail -> { }, false, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK);
    }

    /**
     * Not an upgrade but the end of an actor that continues elsewhere: it
     * drains, and every queued message goes to {@code sink} in order.
     */
    static ActorUpgrade<Object> handingOverMail(ActorRuntime.ActorCodeExecutor candidate,
                                                Consumer<ActorRuntime.ActorInboxMail<Object>> sink) {
        return new ActorUpgrade<>(null, null, candidate,
                ADMITS_ALL, sink, true, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK);
    }

    /**
     * Which messages generation N+1 can read. Generation N handles the others
     * before the switch, and later sends of them fail with
     * {@link ActorRuntime.ActorMessageClosedException}. The predicate must be
     * pure: it runs on sending threads and on the actor's turn. For a compiled
     * actor it only narrows what the declared message types allow.
     */
    public ActorUpgrade<M> admitsQueued(Predicate<? super M> admits) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits, on_rejected, handsOverMail, drainDeadline, deadlinePolicy);
    }

    /**
     * Receives each old message that is lost because {@link DeadlinePolicy#CANCEL}
     * cut generation N short, with its sender, on the actor's turn. Under
     * {@link DeadlinePolicy#ROLL_BACK} no mail is lost and this is never called.
     */
    public ActorUpgrade<M> on_rejected(Consumer<ActorRuntime.ActorInboxMail<M>> sink) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admitsQueued, sink, handsOverMail, drainDeadline, deadlinePolicy);
    }

    public ActorUpgrade<M> drainDeadline(Duration deadline) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admitsQueued, on_rejected, handsOverMail, deadline, deadlinePolicy);
    }

    public ActorUpgrade<M> onDrainDeadline(DeadlinePolicy policy) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admitsQueued, on_rejected, handsOverMail, drainDeadline, policy);
    }

    /**
     * Deadline timers and off-lock outcome publication. The thread only flips
     * upgrade state under the actor's lifecycle lock or settles a Future; it
     * never runs guest or behavior code.
     */
    static final ScheduledExecutorService TIMERS = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "ores-actor-upgrade-deadline");
        thread.setDaemon(true);
        return thread;
    });
}
