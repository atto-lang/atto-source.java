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
 *   <li><b>Old mail.</b> Generation N takes its queued mail up to and including
 *       the last message that N+1 cannot read. A sender learns at once if its
 *       message has no version left to read it
 *       ({@link ActorRuntime.ActorMessageClosedException}).</li>
 *   <li><b>Freeze.</b> Admission of new user mail stops; mail keeps queueing.</li>
 *   <li><b>Drain.</b> Every generation-N invocation finishes on generation N:
 *       queued continuations, owned pending Futures, source tasks and a
 *       suspended receive. Nothing is migrated off a running stack. A
 *       continuation target captured under generation N is refused afterwards,
 *       so old code never runs against the new state.</li>
 *   <li><b>Switch.</b> On the actor's own turn, with nothing of generation N in
 *       flight: either {@link #same_schema rebind} (the heap is kept, offsets
 *       stay valid) or {@link #migrating migrate}, which reads the old heap and
 *       writes a fresh one. Behavior, heap and code generation are installed
 *       together; the old heap is then scrubbed and retired.</li>
 *   <li><b>Queued mail.</b> The other mail runs on generation N+1, in order.
 *       Only a missed deadline under {@link DeadlinePolicy#CANCEL} can leave old
 *       mail behind. It is handed to {@link #on_rejected} with its sender, and
 *       counted.</li>
 * </ol>
 *
 * <p>Rollback: if the drain misses its deadline, or the rebind/migration
 * throws, generation N and its unchanged heap stay installed, a fresh heap is
 * scrubbed and retired, and admission resumes. Waiting never blocks a carrier.</p>
 */
public final class ActorUpgrade<M> {

    /** What a missed drain deadline does (spec ch. 27 rule 12). */
    public enum DeadlinePolicy {
        /** Abandon the upgrade: generation N stays installed and admission resumes. */
        ROLL_BACK,
        /**
         * Cancel generation N's outstanding owned Futures. Their continuations
         * still run on N and observe the cancellation, so cleanup runs; then the
         * switch proceeds without the old mail that is left, which is rejected
         * and counted. If N still has not drained after a second deadline,
         * the upgrade rolls back.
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
     * @param rejectedMail   queued mail that no generation handled; 0 unless the deadline policy is CANCEL
     * @param heapMigrated   whether a fresh heap replaced the old one
     * @param failureType    the failure's class name for a migration rollback, else empty
     * @param cancelledWork  receives and other owned Futures that were cancelled; 0 unless the deadline policy is CANCEL
     * @param lostChanges    how many steps had changed the state since the trial began, if the kept state replaced it
     */
    public record Result(Outcome outcome, long codeGeneration, long rejectedMail,
                         boolean heapMigrated, String failureType, long cancelledWork, long lostChanges) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(failureType, "failureType");
        }

        /** Nothing was cancelled. */
        public Result(Outcome outcome, long codeGeneration, long rejectedMail, boolean heapMigrated, String failureType) {
            this(outcome, codeGeneration, rejectedMail, heapMigrated, failureType, 0, 0);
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

    final Rebind<M> rebind;
    final Migrate<M> migrate;
    /** Source actors only: generation N+1's executor, restored from a checkpoint. */
    final ActorRuntime.ActorCodeExecutor sourceCandidate;
    final Predicate<? super M> admits_queued;
    final Consumer<ActorRuntime.ActorInboxMail<M>> on_rejected;
    final Duration drain_deadline;
    final DeadlinePolicy deadlinePolicy;
    /** The actor moves elsewhere: all its queued mail goes to {@link #on_rejected}, in order. */
    final boolean handOff;
    /** {@link #orKeptState}, or -1. */
    final long mayLose;
    /** {@link #toKeptState} */
    final boolean wantsKept;

    private ActorUpgrade(Rebind<M> rebind, Migrate<M> migrate,
                         ActorRuntime.ActorCodeExecutor sourceCandidate,
                         Predicate<? super M> admits_queued,
                         Consumer<ActorRuntime.ActorInboxMail<M>> on_rejected, Duration drain_deadline,
                         DeadlinePolicy deadlinePolicy, boolean handOff, long mayLose, boolean wantsKept) {
        this.handOff = handOff;
        this.mayLose = mayLose;
        this.wantsKept = wantsKept;
        this.deadlinePolicy = Objects.requireNonNull(deadlinePolicy, "deadlinePolicy");
        this.rebind = rebind;
        this.migrate = migrate;
        this.sourceCandidate = sourceCandidate;
        this.admits_queued = Objects.requireNonNull(admits_queued, "admits_queued");
        this.on_rejected = Objects.requireNonNull(on_rejected, "on_rejected");
        this.drain_deadline = Objects.requireNonNull(drain_deadline, "drain_deadline");
        if (drain_deadline.isNegative() || drain_deadline.isZero()) {
            throw new IllegalArgumentException("drain deadline must be positive");
        }
    }

    public static <M> ActorUpgrade<M> same_schema(Rebind<M> rebind) {
        return new ActorUpgrade<>(Objects.requireNonNull(rebind, "rebind"), null, null,
                message -> true, mail -> { }, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK, false, -1, false);
    }

    public static <M> ActorUpgrade<M> migrating(Migrate<M> migrate) {
        return new ActorUpgrade<>(null, Objects.requireNonNull(migrate, "migrate"), null,
                message -> true, mail -> { }, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK, false, -1, false);
    }

    /**
     * Compiled source actor upgrade. On the actor's own turn, with generation N
     * drained, the current executor checkpoints the actor-owned state and
     * {@code candidate} restores it as generation N+1. Executor, code image
     * and state are then published together; the actor's identity, refs,
     * supervisor and mailbox are kept.
     *
     * <p>The candidate must declare the same CONTROL (supervisor) contract
     * as generation N, a state schema that its state can be carried to, and a
     * message type that can be compared. A mismatch is refused before the freeze, and
     * any snapshot/restore failure rolls back with generation N untouched.</p>
     */
    public static ActorUpgrade<Object> source_checkpoint(ActorRuntime.ActorCodeExecutor candidate) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(candidate.codeImage(), "candidate code image");
        return new ActorUpgrade<>(null, null, candidate,
                message -> true, mail -> { }, DEFAULT_DRAIN_DEADLINE, DeadlinePolicy.ROLL_BACK, false, -1, false);
    }

    /**
     * Which mail generation N+1 reads. The others run on generation N before
     * the switch. Called often and under the actor's lock, so it must only look
     * at the message. A source actor's message type already decides this.
     */
    public ActorUpgrade<M> admits_queued(Predicate<? super M> admits) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits, on_rejected, drain_deadline, deadlinePolicy, handOff, mayLose, wantsKept);
    }

    /** All queued mail goes to {@code sink}, in order, and the candidate runs none of it. */
    ActorUpgrade<M> handOffQueued(Consumer<ActorRuntime.ActorInboxMail<M>> sink) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, mail -> false, sink, drain_deadline, deadlinePolicy, true, mayLose, wantsKept);
    }

    /** Receives each rejected queued message, with its sender, on the actor's turn. */
    public ActorUpgrade<M> on_rejected(Consumer<ActorRuntime.ActorInboxMail<M>> sink) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits_queued, sink, drain_deadline, deadlinePolicy, handOff, mayLose, wantsKept);
    }

    public ActorUpgrade<M> drain_deadline(Duration deadline) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits_queued, on_rejected, deadline, deadlinePolicy, handOff, mayLose, wantsKept);
    }

    /**
     * For an actor that goes back to the version whose state it still keeps (spec ch. 27 section 3.5):
     * if its present state cannot be carried back, take the kept one, unless more than {@code changes}
     * steps have changed the state since.
     */
    public ActorUpgrade<M> orKeptState(long changes) {
        if (changes < 0) throw new IllegalArgumentException("a number of changes is not negative");
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits_queued, on_rejected, drain_deadline, deadlinePolicy, handOff, changes, wantsKept);
    }

    /**
     * For the same actor: take the kept state, whatever the present one is. If more than {@code changes}
     * steps have changed the state by the time it switches, carry the present one back after all.
     */
    public ActorUpgrade<M> toKeptState(long changes) {
        if (changes < 0) throw new IllegalArgumentException("a number of changes is not negative");
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits_queued, on_rejected, drain_deadline, deadlinePolicy, handOff, changes, true);
    }

    public ActorUpgrade<M> on_drain_deadline(DeadlinePolicy policy) {
        return new ActorUpgrade<>(rebind, migrate, sourceCandidate, admits_queued, on_rejected, drain_deadline, policy, handOff, mayLose, wantsKept);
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
