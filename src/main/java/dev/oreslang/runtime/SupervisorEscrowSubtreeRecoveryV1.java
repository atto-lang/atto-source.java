package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in runtime-owned supervisor crash containment. An actor failure enqueues
 * cancellation of every registered supervisory descendant onto a distinct
 * trusted CONTROL executor. No guest policy or synchronous child stop executes
 * in the dying actor's lifecycle lock. The escrow ledger remains the only
 * authority for failure notices, epochs and admission fences.
 *
 * This does not certify physical native/FFI release or auto-create new actors.
 */
final class SupervisorEscrowSubtreeRecoveryV1 {
    /** Only a separately authenticated runtime physical-release source can
     * approve a replacement. A Java done() alone is intentionally insufficient. */
    @FunctionalInterface
    interface PhysicalReleaseVerifier {
        boolean independentlyReclaimed(ActorRuntime.ActorRef<?> ref);
    }

    enum RestartBlocker {
        READY, CONTROL_FAILED, UNKNOWN_NODE, ALREADY_REPLACED, STILL_ALIVE, PENDING_FAILURE,
        DATA_ADMISSIONS_IN_FLIGHT, CHILD_STILL_RUNNING,
        PHYSICAL_RELEASE_UNVERIFIED, PARENT_UNAVAILABLE, RESTART_ESCALATED, COHORT_RETIREMENT_ONLY
    }

    static final class RestartPermit {
        private final long oldNodeId;
        private final long oldGeneration;
        private final long oldParentId;
        private boolean used;
        private RestartPermit(long nodeId, long generation, long parentId) {
            oldNodeId = nodeId;
            oldGeneration = generation;
            oldParentId = parentId;
        }
    }

    /** Readiness notification only: never a replacement or a new permit. */
    static final class RestartWakeup {
        private final RestartPermit permit;
        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private ScheduledFuture<?> timer; // guarded by recovery lock
        private final RestartJob job;
        private RestartWakeup(RestartPermit permit, RestartJob job) {
            this.permit = permit;
            this.job = job;
        }
        CompletionStage<Void> completion() { return ready.minimalCompletionStage(); }
    }

    /**
     * One host-owned automatic replacement attempt. Success means attached
     * and activation requested, not completion of guest initialization.
     */
    static final class RestartJob {
        private final RestartPermit permit;
        private final java.util.function.Supplier<ActorRuntime.ActorRef<?>> spawn;
        private final CompletableFuture<ActorRuntime.ActorRef<?>> result = new CompletableFuture<>();
        private RestartWakeup wakeup; // guarded by recovery lock
        private RestartJob(RestartPermit permit,
                java.util.function.Supplier<ActorRuntime.ActorRef<?>> spawn) {
            this.permit = permit;
            this.spawn = spawn;
        }
        CompletionStage<ActorRuntime.ActorRef<?>> completion() {
            return result.minimalCompletionStage();
        }
    }

    /**
     * One bounded ONE_FOR_ONE circuit shared by an explicitly registered
     * guardian cohort. Each declaration slot keeps its own pending plan.
     * Escrow remains the sole terminal/physical authority.
     */
    private static final class CohortRetirement {
        final long anchorId;
        final int firstSlot;
        final RootRestartGroup group;
        final SupervisorFailureEscrowV1.RestartMember[] selected;
        ActorSupervisorRestartCircuit.RestartPlan budgetPlan;
        // All mutable fields guarded by recovery lock.
        int remaining;
        boolean acceptingReceipts;
        boolean verifying;
        // One staging attempt per admitted episode. Retain ownership until
        // explicit discard or runtime close. Never expose the raw handle.
        CohortStagingClaimV1<ActorRuntime.DormantRestartCohort> stagingClaim;
        CohortRetirement(long anchorId, int firstSlot, RootRestartGroup group,
                SupervisorFailureEscrowV1.RestartMember[] selected) {
            this.anchorId = anchorId;
            this.firstSlot = firstSlot;
            this.group = group;
            this.selected = selected.clone();
            this.remaining = selected.length;
        }
    }

    private static final class RootRestartGroup {
        final ActorSupervisorRestartCircuit circuit;
        final java.util.function.LongSupplier clock;
        // Guarded by the recovery lock. Runtime attachment happens outside
        // that lock; no new decision may overtake an in-flight attachment.
        boolean attaching;
        // Sticky until a future parent-owned cohort activation protocol exists.
        boolean retirementOnly;
        CohortRetirement retirement;
        final int memberCount;
        RootRestartGroup(ActorSupervisorRestartCircuit.Config config,
                java.util.function.LongSupplier clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.circuit = new ActorSupervisorRestartCircuit(config);
            this.memberCount = config.childCount();
        }
    }

    private static final class RootRestartPolicy {
        final RootRestartGroup group;
        final int slot;
        ActorSupervisorRestartCircuit.RestartPlan plan;
        long decidedAt;
        RootRestartPolicy(RootRestartGroup group, int slot) {
            this.group = group;
            this.slot = slot;
        }
    }

    // Guarded by lock. A slot follows its successor, not its physical node.
    private final Map<Long, RootRestartPolicy> rootPolicies = new HashMap<>();

    private final ActorRuntime runtime;
    private final SupervisorFailureEscrowRuntimeBridgeV1 bridge;
    private final Executor control;
    private final PhysicalReleaseVerifier physicalRelease;
    private final Map<Long, ActorRuntime.ActorRef<?>> refs = new HashMap<>();
    private final Object lock = new Object();
    private final SupervisorRecoveryQueueV1 pendingRoots =
            new SupervisorRecoveryQueueV1(SupervisorFailureEscrowV1.MAX_NODES);
    private final Runnable controlWake = this::runControlWake;
    private final Set<RestartPermit> issued = new HashSet<>();
    private final Map<Long, Long> successorIds = new HashMap<>();
    // At most one wakeup per exact issued permit. Guarded by lock.
    private final Map<RestartPermit, RestartWakeup> wakeups = new HashMap<>();
    private final Map<RestartPermit, RestartJob> restartJobs = new HashMap<>();
    private final ThreadLocal<Boolean> submittingWakeup = new ThreadLocal<>();
    private final AtomicReference<Throwable> controlFault = new AtomicReference<>();
    private final ThreadLocal<Boolean> submitting = new ThreadLocal<>();
    private boolean scheduled;

    SupervisorEscrowSubtreeRecoveryV1(
            ActorRuntime runtime,
            SupervisorFailureEscrowRuntimeBridgeV1 bridge,
            Executor control,
            PhysicalReleaseVerifier physicalRelease) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.control = Objects.requireNonNull(control, "control");
        this.physicalRelease = Objects.requireNonNull(physicalRelease, "physicalRelease");
        runtime.requireSupervisorShutdownAuthority("create supervisor CONTROL recovery");
        bridge.installRecovery(this);
    }

    /** Attach-before-activation is enforced by ActorRuntime, not by a guest. */
    long attach(ActorRuntime.ActorRef<?> ref, ActorRuntime.ActorRef<?> supervisor) {
        runtime.requireSupervisorShutdownAuthority("attach supervisor recovery actor");
        if (controlFault.get() != null) throw new IllegalStateException("CONTROL fault");
        // The bridge now publishes the coordinator ref INSIDE its ledger
        // admission transaction. A concurrent supervisor failure cannot
        // observe a registered ledger node without this physical ActorRef.
        // Do not hold coordinator.lock when acquiring runtime lifecycle locks.
        long nodeId = bridge.attach(ref, supervisor);
        synchronized (lock) {
            if (refs.get(nodeId) != ref) {
                throw new IllegalStateException("host actor CONTROL attachment was not atomically published");
            }
        }
        return nodeId;
    }

    /**
     * Invoked exclusively by the owning runtime while escrow's monitor is
     * held and before a spawned child is visible in the actors registry.
     * Does not execute guest callbacks or schedule CONTROL work.
     */
    void registerInheritedChildFromRuntime(long nodeId, ActorRuntime.ActorRef<?> ref) {
        Objects.requireNonNull(ref, "ref");
        synchronized (lock) {
            if (controlFault.get() != null) {
                throw new IllegalStateException("CONTROL coordinator is faulted");
            }
            if (refs.putIfAbsent(nodeId, ref) != null) {
                throw new IllegalStateException("duplicate registered child CONTROL node");
            }
        }
    }

    void rollbackInheritedChildFromRuntime(long nodeId, ActorRuntime.ActorRef<?> ref) {
        synchronized (lock) {
            if (refs.get(nodeId) != ref || refs.remove(nodeId) != ref) {
                throw new IllegalStateException("CONTROL child rollback lost its registration");
            }
        }
    }

    /**
     * Host-only explicit opt-in. As with attach(), callers must not activate
     * the actor until registration returns. Convenience wrapper for a
     * one-slot guardian cohort.
     */
    long attachRestartManagedRoot(ActorRuntime.ActorRef<?> ref,
            ActorSupervisorRestartCircuit.Config config) {
        return attachRestartManagedRoot(ref, config, System::nanoTime);
    }

    // Package-private trusted clock injection for deterministic host tests.
    long attachRestartManagedRoot(ActorRuntime.ActorRef<?> ref,
            ActorSupervisorRestartCircuit.Config config,
            java.util.function.LongSupplier clock) {
        runtime.requireSupervisorShutdownAuthority("attach restart-managed guardian child");
        Objects.requireNonNull(ref, "ref");
        return attachRestartManagedRoots(List.of(ref), config, clock).get(0);
    }

    /**
     * Register a fixed declaration-ordered guardian cohort before activation.
     * All members share one intensity window and sticky escalation, but
     * ONE_FOR_ONE plans remain per slot. No guest receives the policy handle.
     */
    List<Long> attachRestartManagedRoots(List<? extends ActorRuntime.ActorRef<?>> roots,
            ActorSupervisorRestartCircuit.Config config) {
        return attachRestartManagedRoots(roots, config, System::nanoTime);
    }

    List<Long> attachRestartManagedRoots(List<? extends ActorRuntime.ActorRef<?>> roots,
            ActorSupervisorRestartCircuit.Config config,
            java.util.function.LongSupplier clock) {
        runtime.requireSupervisorShutdownAuthority("attach restart-managed guardian cohort");
        var actors = List.copyOf(Objects.requireNonNull(roots, "roots"));
        Objects.requireNonNull(config, "config");
        if (actors.size() != config.childCount())
            throw new IllegalArgumentException("cohort size must match restart circuit child count");
        var identities = new HashSet<ActorRuntime.ActorId>();
        for (var actor : actors) {
            if (!identities.add(actor.id()))
                throw new IllegalArgumentException("duplicate actor in restart cohort");
        }
        var group = new RootRestartGroup(config, clock);
        long now = group.clock.getAsLong();
        for (int slot = 0; slot < actors.size(); slot++)
            group.circuit.admitGeneration(slot, actors.get(slot).generation(), now);
        var ids = new ArrayList<Long>(actors.size());
        try {
            for (int slot = 0; slot < actors.size(); slot++) {
                long id = attach(actors.get(slot), null);
                ids.add(id);
                synchronized (lock) {
                    rootPolicies.put(id, new RootRestartPolicy(group, slot));
                }
            }
            return List.copyOf(ids);
        } catch (RuntimeException | Error failure) {
            // Partial host registration is not a valid smaller cohort.
            // Preserve all existing ledger fences and poison CONTROL.
            controlFault.compareAndSet(null, failure);
            throw failure;
        }
    }

    /**
     * Explicit trusted-host retirement-only operation for a managed guardian
     * cohort. Records a group budget decision after atomic fencing, but
     * is NOT automatic group restart or authority to publish replacements.
     *
     * Close replacement admission for the entire roster before releasing the
     * recovery lock. Then fence the selected suffix/all members in the ledger
     * without holding that lock (runtime publication acquires ledger before
     * recovery). Queue structured cancellation only after the atomic fence.
     * A rejected ledger transaction leaves the roster retirement-only; an
     * external parent must reconcile it. Unselected actors remain unfenced.
     * Only the highest selected slot is requested initially. Each verified
     * receipt authorizes the next lower slot's retirement request. Independent
     * actor failure or external cancellation can still terminate a member early.
     */
    void retireRestartManagedCohort(long failedNode,
            ActorSupervisorRestartCircuit.Strategy strategy) {
        runtime.requireSupervisorShutdownAuthority("retire supervisor restart cohort");
        Objects.requireNonNull(strategy, "strategy");
        if (strategy == ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ONE)
            throw new IllegalArgumentException("use existing single-slot recovery");
        var terminal = bridge.snapshot().get(failedNode);
        if (terminal == null || terminal.alive() || !terminal.fenced())
            throw new IllegalStateException("cohort retirement requires terminal anchor");
        final SupervisorFailureEscrowV1.RestartMember[] selected;
        final CohortRetirement retirement;
        synchronized (lock) {
            var anchor = rootPolicies.get(failedNode);
            if (controlFault.get() != null || anchor == null)
                throw new IllegalStateException("unknown or faulted managed cohort");
            var group = anchor.group;
            if (group.attaching || group.retirementOnly || group.circuit.escalated())
                throw new IllegalStateException("cohort not available for retirement");
            var roster = new SupervisorFailureEscrowV1.RestartMember[group.memberCount];
            for (var entry : rootPolicies.entrySet()) {
                var policy = entry.getValue();
                if (policy.group != group) continue;
                long node = entry.getKey();
                var ref = refs.get(node);
                if (policy.plan != null || issued.stream().anyMatch(p -> p.oldNodeId == node)
                        || ref == null || roster[policy.slot] != null
                        || ref.generation() != group.circuit.generation(policy.slot))
                    throw new IllegalStateException("cohort roster or pending restart conflict");
                roster[policy.slot] = new SupervisorFailureEscrowV1.RestartMember(
                        node, ref.generation());
            }
            for (var member : roster) {
                if (member == null) throw new IllegalStateException("incomplete cohort roster");
            }
            if (roster[anchor.slot].id() != failedNode
                    || roster[anchor.slot].generation() != terminal.generation())
                throw new IllegalStateException("stale terminal cohort anchor");
            int first = strategy == ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ALL
                    ? 0 : anchor.slot;
            selected = java.util.Arrays.copyOfRange(roster, first, roster.length);
            retirement = new CohortRetirement(failedNode, first, group, selected);
            group.retirement = retirement;
            group.retirementOnly = true;
        }
        // No recovery lock may be held while entering the ledger.
        bridge.fenceRestartCohort(failedNode, terminal.generation(), selected);
        synchronized (lock) {
            try {
                var group = retirement.group;
                var anchor = rootPolicies.get(failedNode);
                if (controlFault.get() != null)
                    throw new IllegalStateException("CONTROL fault before cohort budget admission");
                // A terminal ledger notice is NOT proof of physical release.
                // Charge the complete selected span once; escalation still
                // permits retirement, never replacement.
                var plan = group.circuit.onExitAwaitingQuiescence(anchor.slot,
                        terminal.generation(), ActorSupervisorRestartCircuit.RestartPolicy.PERMANENT,
                        ActorSupervisorRestartCircuit.ExitClass.NORMAL, strategy,
                        group.clock.getAsLong());
                retirement.budgetPlan = plan;
                if (plan.kind() == ActorSupervisorRestartCircuit.DecisionKind.RESTART) {
                    retirement.stagingClaim = new CohortStagingClaimV1<>(plan.decisionSequence());
                    if (plan.firstChild() != retirement.firstSlot
                            || plan.width() != selected.length
                            || plan.chargedRestarts() != selected.length)
                        throw new IllegalStateException("cohort budget span mismatch");
                } else if (plan.kind() != ActorSupervisorRestartCircuit.DecisionKind.ESCALATE) {
                    throw new IllegalStateException("unexpected cohort budget decision");
                }
            } catch (RuntimeException | Error failure) {
                controlFault.compareAndSet(null, failure);
                throw failure;
            }
        }
        // Do not batch cancellation requests. The next slot must wait for
        // the previous selected subtree's independently verified release.
        requestNextCohortRetirement(retirement, selected[selected.length - 1]);
        synchronized (lock) {
            if (controlFault.get() != null)
                throw new IllegalStateException("cohort CONTROL cancellation faulted",
                        controlFault.get());
            retirement.acceptingReceipts = true;
        }
    }

    /** The caller owns initialization or the single-flight receipt claim.
     * Never submit CONTROL while holding the recovery monitor. If submission
     * faults, preserve the already committed receipt and leave the rest of
     * the cohort fenced; parent reconciliation is required. */
    private void requestNextCohortRetirement(CohortRetirement retirement,
            SupervisorFailureEscrowV1.RestartMember member) {
        if (controlFault.get() == null) failedFromRuntime(member.id());
        synchronized (lock) {
            if (controlFault.get() != null) {
                retirement.acceptingReceipts = false;
                throw new IllegalStateException("cohort fenced but CONTROL cancellation faulted",
                        controlFault.get());
            }
        }
    }

    /**
     * Record one verified subtree in reverse declaration order. This is an
     * ordered observation of irreversible physical release and the only
     * path advancing coordinator-owned sibling cancellation. The triggering
     * failure and independent external termination remain exceptions to
     * physical completion ordering.
     *
     * No caller-provided boolean or DONE alone is authoritative. The existing
     * trusted verifier must certify irreversible release for each exact
     * runtime-minted reference. The ledger must already be terminal, fenced,
     * fully acknowledged and free of pre-fence DATA obligations.
     * A single verification claim excludes duplicate/reentrant callers;
     * neither the ledger nor external verifier is invoked under recovery lock.
     * No successful receipt reopens replacement admission.
     */
    boolean acknowledgeRetiredCohortMember(long anchorNode, long memberNode,
            long generation) {
        runtime.requireSupervisorShutdownAuthority("verify supervisor cohort quiescence");
        final CohortRetirement retirement;
        synchronized (lock) {
            RootRestartPolicy anchor = rootPolicies.get(anchorNode);
            if (controlFault.get() != null || anchor == null) return false;
            retirement = anchor.group.retirement;
            if (retirement == null || retirement.anchorId != anchorNode
                    || !retirement.acceptingReceipts || retirement.verifying
                    || retirement.remaining == 0) return false;
            var expected = retirement.selected[retirement.remaining - 1];
            if (expected.id() != memberNode || expected.generation() != generation)
                return false;
            retirement.verifying = true;
        }
        try {
            if (!verifyRetiredSubtree(memberNode, generation)) return false;
            final SupervisorFailureEscrowV1.RestartMember next;
            synchronized (lock) {
                if (controlFault.get() != null || !retirement.acceptingReceipts)
                    return false;
                // Record the same exact generation in the circuit before
                // advancing the coordinator. Escalated plans have no pending
                // replacement slots, but must still retire physically.
                if (retirement.budgetPlan.kind() == ActorSupervisorRestartCircuit.DecisionKind.RESTART) {
                    int slot = retirement.firstSlot + retirement.remaining - 1;
                    try {
                        if (!retirement.group.circuit.acknowledgeQuiesced(slot, generation,
                                retirement.group.clock.getAsLong()))
                            throw new IllegalStateException("circuit rejected verified cohort receipt");
                    } catch (RuntimeException | Error failure) {
                        controlFault.compareAndSet(null, failure);
                        retirement.acceptingReceipts = false;
                        throw failure;
                    }
                }
                retirement.remaining--;
                next = retirement.remaining == 0 ? null
                        : retirement.selected[retirement.remaining - 1];
            }
            // Retain the single-flight claim until submission returns. A
            // competing receipt cannot overtake the next cancellation request.
            // Submission failure does not undo the already recorded release.
            if (next != null) requestNextCohortRetirement(retirement, next);
            return true;
        } finally {
            synchronized (lock) { retirement.verifying = false; }
        }
    }

    /**
     * Prepare real dormant cells only for an admitted, completely retired
     * cohort. The exact old generation roster comes from the fenced plan,
     * never from host input. This is not circuit commit or live publication.
     * A failed attempt is terminal for staging; parent reconciliation required.
     */
    long[] stageRetiredCohort(long anchorNode, long episode,
            List<? extends ActorRuntime.BehaviorFactory<?>> factories) {
        runtime.requireSupervisorShutdownAuthority("stage verified supervisor cohort");
        var roster = List.copyOf(Objects.requireNonNull(factories, "factories"));
        final CohortRetirement retirement;
        final long[] old;
        synchronized (lock) {
            var anchor = rootPolicies.get(anchorNode);
            retirement = anchor == null ? null : anchor.group.retirement;
            if (controlFault.get() != null || retirement == null
                    || retirement.anchorId != anchorNode
                    || !retirement.acceptingReceipts || retirement.verifying
                    || retirement.remaining != 0 || retirement.stagingClaim == null
                    || !retirement.stagingClaim.canBegin(episode)
                    || retirement.budgetPlan == null
                    || retirement.budgetPlan.kind() != ActorSupervisorRestartCircuit.DecisionKind.RESTART
                    || retirement.budgetPlan.decisionSequence() != episode
                    || retirement.group.circuit.escalated()
                    || roster.size() != retirement.selected.length)
                throw new IllegalStateException("cohort staging not admitted");
            old = new long[retirement.selected.length];
            for (int i = 0; i < old.length; i++) {
                int slot = retirement.firstSlot + i;
                old[i] = retirement.selected[i].generation();
                if (retirement.group.circuit.generation(slot) != old[i]
                        || !retirement.group.circuit.restartPending(slot)
                        || !retirement.group.circuit.restartQuiesced(slot))
                    throw new IllegalStateException("cohort circuit receipt mismatch");
            }
            retirement.stagingClaim.begin(episode);
        }
        ActorRuntime.DormantRestartCohort reservation = null;
        try {
            // Runtime lifecycle locks are never acquired under recovery lock.
            reservation = runtime.reserveDormantRestartCohort(episode, old, roster, bridge, retirement.selected);
            long[] staged = runtime.dormantRestartGenerations(reservation, episode);
            synchronized (lock) {
                if (controlFault.get() != null)
                    throw new IllegalStateException("CONTROL fault during cohort staging");
                retirement.stagingClaim.finishReservation(reservation);
            }
            return staged;
        } catch (RuntimeException | Error failure) {
            if (reservation != null) {
                try {
                    // Close may have released this exact handle before issuance.
                    runtime.discardOwnedDormantRestartCohort(reservation, episode);
                } catch (RuntimeException | Error cleanup) {
                    if (failure != cleanup) failure.addSuppressed(cleanup);
                    controlFault.compareAndSet(null, cleanup);
                }
            }
            synchronized (lock) { retirement.stagingClaim.failReservation(); }
            throw failure;
        }
    }

    /** Discard an admitted staging reservation exactly once. Do not refund
     * restart budget or allow retry of the same episode after disposal. */
    void discardStagedCohort(long anchorNode, long episode) {
        runtime.requireSupervisorShutdownAuthority("discard staged supervisor cohort");
        final CohortRetirement retirement;
        final ActorRuntime.DormantRestartCohort reservation;
        synchronized (lock) {
            var anchor = rootPolicies.get(anchorNode);
            retirement = anchor == null ? null : anchor.group.retirement;
            if (retirement == null || retirement.anchorId != anchorNode
                    || retirement.budgetPlan == null
                    || retirement.budgetPlan.decisionSequence() != episode
                    || retirement.stagingClaim == null)
                throw new IllegalStateException("no matching staged cohort");
            // Close may already have physically released the staged handle.
            // Never steal an in-flight DISCARDING operation's completion.
            if (retirement.stagingClaim.phase() == CohortStagingClaimV1.Phase.STAGED
                    && retirement.stagingClaim.reconcileReleased(episode)) return;
            reservation = retirement.stagingClaim.takeForDiscard(episode);
        }
        try {
            runtime.discardOwnedDormantRestartCohort(reservation, episode);
        } catch (RuntimeException | Error failure) {
            // Preserve the retained claim and sticky fault, not a false receipt.
            controlFault.compareAndSet(null, failure);
            throw failure;
        }
        synchronized (lock) { retirement.stagingClaim.finishDiscard(); }
    }

    /** Detached budget evidence; never a replacement permit. */
    ActorSupervisorRestartCircuit.RestartPlan cohortBudgetPlan(long anchorNode) {
        runtime.requireSupervisorShutdownAuthority("inspect supervisor cohort budget");
        synchronized (lock) {
            var anchor = rootPolicies.get(anchorNode);
            var retirement = anchor == null ? null : anchor.group.retirement;
            if (retirement == null || retirement.anchorId != anchorNode
                    || retirement.budgetPlan == null)
                throw new IllegalStateException("cohort budget not decided");
            return retirement.budgetPlan;
        }
    }

    /** Diagnostic only; zero never authorizes a successor. */
    ActorSupervisorRestartCircuit.Snapshot cohortBudgetSnapshot(long anchorNode) {
        runtime.requireSupervisorShutdownAuthority("inspect supervisor cohort budget counters");
        synchronized (lock) {
            var anchor = rootPolicies.get(anchorNode);
            var retirement = anchor == null ? null : anchor.group.retirement;
            if (retirement == null || retirement.anchorId != anchorNode
                    || retirement.budgetPlan == null)
                throw new IllegalStateException("cohort budget not decided");
            return retirement.group.circuit.snapshot(retirement.group.clock.getAsLong());
        }
    }

    /** Diagnostic only; zero never authorizes a successor. */
    int cohortQuiescenceRemaining(long anchorNode) {
        runtime.requireSupervisorShutdownAuthority("inspect supervisor cohort quiescence");
        synchronized (lock) {
            var anchor = rootPolicies.get(anchorNode);
            var retirement = anchor == null ? null : anchor.group.retirement;
            if (controlFault.get() != null || retirement == null
                    || retirement.anchorId != anchorNode || !retirement.acceptingReceipts)
                throw new IllegalStateException("cohort retirement is not verifiable");
            return retirement.remaining;
        }
    }

    private boolean verifyRetiredSubtree(long nodeId, long generation) {
        var states = bridge.snapshot();
        var root = states.get(nodeId);
        if (root == null || root.generation() != generation
                || root.alive() || !root.fenced()) return false;
        // The fence forbids new descendants and permits. Terminal nodes
        // cannot become live again; receipts and reservations only settle.
        var exactRefs = new ArrayList<ActorRuntime.ActorRef<?>>();
        for (var entry : states.entrySet()) {
            long id = entry.getKey();
            if (id != nodeId && !isBelow(id, nodeId, states)) continue;
            var status = entry.getValue();
            if (status.alive() || !status.fenced() || status.pending()) return false;
            ActorRuntime.ActorRef<?> ref;
            synchronized (lock) { ref = refs.get(id); }
            if (ref == null || ref.generation() != status.generation()
                    || !ref.done().isDone()) return false;
            exactRefs.add(ref);
        }
        if (bridge.dataInFlightInSubtree(nodeId) != 0) return false;
        // All logical and runtime prerequisites are checked before any
        // external physical verifier call. A TRUE must be irreversible for
        // the exact reference; a transient observation is not a receipt.
        for (var ref : exactRefs) {
            if (!physicalRelease.independentlyReclaimed(ref)) return false;
        }
        return true;
    }

    /** Called only from the already-fenced runtime failure publication path. */
    void failedFromRuntime(long failedNode) {
        boolean submit = false;
        synchronized (lock) {
            if (!pendingRoots.offer(failedNode)) {
                controlFault.compareAndSet(null, pendingRoots.capacityFailure());
                return;
            }
            if (!scheduled && controlFault.get() == null) {
                scheduled = true;
                submit = true;
            }
        }
        if (submit) submitControl();
    }

    private void submitControl() {
        // An inline executor is forbidden: its body would run while actor
        // lifecycleLock is held by the failing actor. Fail closed instead.
        submitting.set(Boolean.TRUE);
        try {
            control.execute(controlWake);
        } catch (RuntimeException | Error rejected) {
            controlFault.compareAndSet(null, rejected);
        } finally {
            submitting.remove();
        }
    }

    private final IllegalStateException invalidCarrier = new IllegalStateException(
            "supervision CONTROL executed inline or on an actor carrier");

    private void runControlWake() {
        if (Boolean.TRUE.equals(submitting.get())
                || ActorRuntime.inActorExecution()
                || ActorRuntime.inActorGroupMailmanExecution()) {
            controlFault.compareAndSet(null, invalidCarrier);
            return;
        }
        drain();
    }

    private void drain() {
        while (controlFault.get() == null) {
            final long root;
            synchronized (lock) {
                root = pendingRoots.poll();
                if (root == 0) {
                    scheduled = false;
                    return;
                }
            }
            try {
                cancelRegisteredSubtree(root);
            } catch (RuntimeException | Error failure) {
                controlFault.compareAndSet(null, failure);
            }
        }
    }

    private void cancelRegisteredSubtree(long root) {
        Map<Long, SupervisorFailureEscrowV1.NodeStatus> states = bridge.snapshot();
        if (!states.containsKey(root)) throw new IllegalStateException("unknown failing supervisor");
        List<Long> descendants = new ArrayList<>();
        for (long candidate : states.keySet()) {
            if (candidate == root || isBelow(candidate, root, states)) descendants.add(candidate);
        }
        descendants.sort(Comparator.comparingInt(
                (Long id) -> depth(id, states)).reversed());
        for (long id : descendants) {
            ActorRuntime.ActorRef<?> ref;
            synchronized (lock) { ref = refs.get(id); }
            if (ref == null) throw new IllegalStateException("missing registered CONTROL ActorRef");
            if (!ref.done().isDone()) {
                // cancel() is a nonblocking structured request. stop() would
                // park a host worker for up to CLOSE_WAIT_NANOS and is forbidden.
                runtime.cancel(ref);
            }
        }
    }

    private static boolean isBelow(long node, long ancestor,
            Map<Long, SupervisorFailureEscrowV1.NodeStatus> states) {
        long parent = states.get(node).parentId();
        int visited = 0;
        while (parent != 0) {
            if (parent == ancestor) return true;
            if (++visited > SupervisorFailureEscrowV1.MAX_DEPTH)
                throw new IllegalStateException("supervision parent cycle");
            var value = states.get(parent);
            if (value == null) throw new IllegalStateException("missing supervisor ancestor");
            parent = value.parentId();
        }
        return false;
    }

    private static int depth(long node,
            Map<Long, SupervisorFailureEscrowV1.NodeStatus> states) {
        int depth = 0;
        long id = node;
        while (id != 0) {
            if (++depth > SupervisorFailureEscrowV1.MAX_DEPTH)
                throw new IllegalStateException("supervision depth exceeded");
            var current = states.get(id);
            if (current == null) throw new IllegalStateException("unknown parent");
            id = current.parentId();
        }
        return depth;
    }

    /** Conservative preflight: no restart without all descendant termination,
     * ACK of all affected failures and separate physical-release evidence. */
    RestartBlocker restartBlocker(long nodeId) {
        runtime.requireSupervisorShutdownAuthority("inspect supervisor restart safety");
        if (controlFault.get() != null) return RestartBlocker.CONTROL_FAILED;
        var states = bridge.snapshot();
        var root = states.get(nodeId);
        if (root == null || nodeId == 1) return RestartBlocker.UNKNOWN_NODE;
        synchronized (lock) {
            if (successorIds.containsKey(nodeId)) return RestartBlocker.ALREADY_REPLACED;
            RootRestartPolicy policy = rootPolicies.get(nodeId);
            if (policy != null && policy.group.retirementOnly)
                return RestartBlocker.COHORT_RETIREMENT_ONLY;
            if (policy != null && policy.group.circuit.escalated())
                return RestartBlocker.RESTART_ESCALATED;
        }
        if (root.alive()) return RestartBlocker.STILL_ALIVE;
        if (root.parentId() != 1) {
            long currentParent;
            synchronized (lock) {
                currentParent = successorIds.getOrDefault(root.parentId(), root.parentId());
            }
            var parent = states.get(currentParent);
            if (parent == null || !parent.alive() || parent.fenced())
                return RestartBlocker.PARENT_UNAVAILABLE;
        }
        // One accepted-but-still-settling DATA permit is sufficient to deny
        // reuse of the subtree. Java DONE and a test-only release oracle
        // cannot erase a logical admission that predates the crash fence.
        if (bridge.dataInFlightInSubtree(nodeId) != 0)
            return RestartBlocker.DATA_ADMISSIONS_IN_FLIGHT;
        // Gate precedence must be invariant under Map.copyOf() iteration
        // order. Never consult an external physical-release verifier while
        // any descendant has an unacknowledged failure CONTROL receipt.
        for (var entry : states.entrySet()) {
            long id = entry.getKey();
            if (id != nodeId && !isBelow(id, nodeId, states)) continue;
            if (entry.getValue().pending()) return RestartBlocker.PENDING_FAILURE;
        }
        // A completed parent is not sufficient while any child still runs.
        for (var entry : states.entrySet()) {
            long id = entry.getKey();
            if (id != nodeId && !isBelow(id, nodeId, states)) continue;
            ActorRuntime.ActorRef<?> ref;
            synchronized (lock) { ref = refs.get(id); }
            if (ref == null || !ref.done().isDone())
                return RestartBlocker.CHILD_STILL_RUNNING;
        }
        // Only after the whole subtree is DONE and fully ACKed may the
        // authenticated physical verifier inspect external resource receipts.
        for (var entry : states.entrySet()) {
            long id = entry.getKey();
            if (id != nodeId && !isBelow(id, nodeId, states)) continue;
            ActorRuntime.ActorRef<?> ref;
            synchronized (lock) { ref = refs.get(id); }
            if (!physicalRelease.independentlyReclaimed(ref))
                return RestartBlocker.PHYSICAL_RELEASE_UNVERIFIED;
        }
        return RestartBlocker.READY;
    }

    /** Reserve a single-use generation-fenced restart. No new actor is started
     * here. The host must separately attach a new runtime-minted ActorRef. */
    RestartPermit reserveRestart(long nodeId) {
        runtime.requireSupervisorShutdownAuthority("reserve supervisor replacement");
        if (restartBlocker(nodeId) != RestartBlocker.READY)
            throw new IllegalStateException("subtree is not safely reclaimed");
        var old = bridge.snapshot().get(nodeId);
        var permit = new RestartPermit(nodeId, old.generation(), old.parentId());
        final RootRestartPolicy policy;
        synchronized (lock) { policy = rootPolicies.get(nodeId); }
        synchronized (lock) {
            if (controlFault.get() != null || successorIds.containsKey(nodeId) ||
                    issued.stream().anyMatch(p -> p.oldNodeId == nodeId)) {
                throw new IllegalStateException("restart already reserved or committed");
            }
            if (policy != null) {
                if (policy.group.retirementOnly)
                    throw new IllegalStateException("cohort retirement-only; replacement denied");
                if (policy.group.attaching)
                    throw new IllegalStateException("cohort replacement attachment in progress");
                // Only a trusted nonblocking monotonic clock may be injected.
                // Sample in the same order as decisions across all slots.
                long now = policy.group.clock.getAsLong();
                // We have passed terminal ACK and independent physical release.
                // PERMANENT treats normal and abnormal exits identically.
                // Charge exactly once per old generation, not per retry.
                if (policy.plan == null) {
                    policy.plan = policy.group.circuit.onExit(policy.slot, old.generation(),
                            ActorSupervisorRestartCircuit.RestartPolicy.PERMANENT,
                            ActorSupervisorRestartCircuit.ExitClass.NORMAL,
                            ActorSupervisorRestartCircuit.Strategy.ONE_FOR_ONE, now);
                    policy.decidedAt = now;
                }
                if (policy.plan.kind() != ActorSupervisorRestartCircuit.DecisionKind.RESTART)
                    throw new IllegalStateException("restart circuit escalated; parent recovery required");
            }
            issued.add(permit);
        }
        return permit;
    }

    /**
     * Nonblocking host scheduler input; no sleep or new timer thread. The
     * actual attach path independently checks the circuit's elapsed-time gate.
     */
    long restartDelayRemainingNanos(RestartPermit permit) {
        runtime.requireSupervisorShutdownAuthority("inspect remaining restart backoff");
        Objects.requireNonNull(permit, "permit");
        synchronized (lock) { return remainingDelayLocked(permit); }
    }

    private long remainingDelayLocked(RestartPermit permit) {
        if (!issued.contains(permit) || permit.used || controlFault.get() != null)
            throw new IllegalStateException("stale restart permit or CONTROL fault");
        RootRestartPolicy policy = rootPolicies.get(permit.oldNodeId);
        if (policy == null) return 0L;
        if (policy.group.retirementOnly || policy.group.circuit.escalated() || policy.plan == null)
            throw new IllegalStateException("restart permit no longer admitted");
        long elapsed = policy.group.clock.getAsLong() - policy.decidedAt;
        if (elapsed < 0L) throw new IllegalStateException("restart clock regressed");
        return Math.max(0L, policy.plan.delayNanos() - elapsed);
    }

    /**
     * Schedule one cancellable readiness notification on a caller-owned
     * trusted scheduler, then hand it to the existing queued CONTROL
     * executor. No actor is created, no carrier sleeps, and no permit is
     * consumed. The actual attachment still checks every admission gate.
     */
    RestartWakeup scheduleRestartWakeup(RestartPermit permit,
            ScheduledExecutorService scheduler) {
        runtime.requireSupervisorShutdownAuthority("schedule supervisor restart wakeup");
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(scheduler, "scheduler");
        return scheduleWakeup(permit, scheduler, null);
    }

    /**
     * Explicit opt-in automatic replacement after the already admitted
     * guardian permit becomes ready. The runtime creates a fresh dormant
     * private actor from the compiler-compatible BehaviorFactory. The
     * factory itself runs in actor initialization, not on CONTROL.
     */
    <M> RestartJob scheduleRestartReplacement(RestartPermit permit,
            ScheduledExecutorService scheduler, ActorRuntime.BehaviorFactory<M> factory) {
        runtime.requireSupervisorShutdownAuthority("schedule automatic supervisor replacement");
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(factory, "factory");
        var job = new RestartJob(permit, () -> runtime.spawnPrivate(factory));
        scheduleWakeup(permit, scheduler, job);
        return job;
    }

    private RestartWakeup scheduleWakeup(RestartPermit permit,
            ScheduledExecutorService scheduler, RestartJob job) {
        var wakeup = new RestartWakeup(permit, job);
        final long delay;
        synchronized (lock) {
            delay = remainingDelayLocked(permit);
            if (wakeups.containsKey(permit) || restartJobs.containsKey(permit))
                throw new IllegalStateException("restart wakeup or replacement already scheduled");
            if (job != null) {
                if (permit.oldParentId != 1L || !rootPolicies.containsKey(permit.oldNodeId))
                    throw new IllegalStateException("automatic restart requires a managed guardian slot");
                restartJobs.put(permit, job);
                job.wakeup = wakeup;
            }
            wakeups.put(permit, wakeup);
        }

        try {
            submittingWakeup.set(Boolean.TRUE);
            ScheduledFuture<?> timer;
            try {
                timer = scheduler.schedule(() -> dispatchRestartWakeup(wakeup),
                        delay, TimeUnit.NANOSECONDS);
            } finally {
                submittingWakeup.remove();
            }
            boolean retained;
            synchronized (lock) {
                retained = wakeups.get(permit) == wakeup;
                if (retained) wakeup.timer = timer;
            }
            if (!retained) timer.cancel(false);
        } catch (RuntimeException | Error failure) {
            finishRestartWakeup(wakeup, failure);
            throw failure;
        }
        return wakeup;
    }

    private void dispatchRestartWakeup(RestartWakeup wakeup) {
        if (Boolean.TRUE.equals(submittingWakeup.get())
                || ActorRuntime.inActorExecution()
                || ActorRuntime.inActorGroupMailmanExecution()) {
            finishRestartWakeup(wakeup, new IllegalStateException(
                    "restart timer executed inline or on actor carrier"));
            return;
        }
        synchronized (lock) {
            if (wakeups.get(wakeup.permit) != wakeup) return;
        }
        submittingWakeup.set(Boolean.TRUE);
        try {
            control.execute(() -> {
                if (Boolean.TRUE.equals(submittingWakeup.get())
                        || ActorRuntime.inActorExecution()
                        || ActorRuntime.inActorGroupMailmanExecution()) {
                    finishRestartWakeup(wakeup, new IllegalStateException(
                            "restart wakeup CONTROL executed inline or on actor carrier"));
                    return;
                }
                finishRestartWakeup(wakeup, null);
            });
        } catch (RuntimeException | Error failure) {
            finishRestartWakeup(wakeup, failure);
        } finally {
            submittingWakeup.remove();
        }
    }

    private void finishRestartWakeup(RestartWakeup wakeup, Throwable failure) {
        synchronized (lock) {
            if (!wakeups.remove(wakeup.permit, wakeup)) return;
            if (failure == null) {
                try {
                    if (remainingDelayLocked(wakeup.permit) != 0)
                        throw new IllegalStateException("restart timer fired before backoff elapsed");
                } catch (RuntimeException | Error denied) {
                    failure = denied;
                }
            }
        }
        // Host continuations must never run under recovery/admission locks.
        if (failure == null) {
            if (wakeup.job != null) runRestartJob(wakeup.job);
            wakeup.ready.complete(null);
        } else {
            if (wakeup.job != null) finishRestartJob(wakeup.job, null, failure);
            wakeup.ready.completeExceptionally(failure);
        }
    }

    private void runRestartJob(RestartJob job) {
        ActorRuntime.ActorRef<?> replacement = null;
        try {
            synchronized (lock) {
                if (restartJobs.get(job.permit) != job
                        || remainingDelayLocked(job.permit) != 0)
                    throw new IllegalStateException("automatic restart no longer admitted");
            }
            // Recheck physical release BEFORE allocating the dormant actor.
            if (restartBlocker(job.permit.oldNodeId) != RestartBlocker.READY)
                throw new IllegalStateException("automatic restart subtree not reclaimed");
            replacement = Objects.requireNonNull(job.spawn.get(), "replacement");
            // The internal claim is required all the way through admission.
            // Any competing manual attach or duplicate job loses.
            attachReplacement(job.permit, replacement, null, job);
            replacement.getReady(); // nonblocking activation; never await on CONTROL
            finishRestartJob(job, replacement, null);
        } catch (RuntimeException | Error failure) {
            if (replacement != null) {
                try {
                    runtime.cancel(replacement);
                } catch (RuntimeException | Error cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                    controlFault.compareAndSet(null, cleanupFailure);
                }
            }
            finishRestartJob(job, null, failure);
        }
    }

    private void finishRestartJob(RestartJob job, ActorRuntime.ActorRef<?> replacement,
            Throwable failure) {
        synchronized (lock) {
            if (!restartJobs.remove(job.permit, job)) return;
        }
        if (failure == null) job.result.complete(replacement);
        else job.result.completeExceptionally(failure);
    }

    boolean cancelRestartJob(RestartJob job) {
        runtime.requireSupervisorShutdownAuthority("cancel automatic supervisor replacement");
        Objects.requireNonNull(job, "job");
        // Once CONTROL has claimed the wakeup, cancellation loses rather
        // than interrupting creation or recalling an attached actor.
        return cancelRestartWakeup(job.wakeup);
    }

    boolean cancelRestartWakeup(RestartWakeup wakeup) {
        runtime.requireSupervisorShutdownAuthority("cancel supervisor restart wakeup");
        Objects.requireNonNull(wakeup, "wakeup");
        final ScheduledFuture<?> timer;
        synchronized (lock) {
            if (!wakeups.remove(wakeup.permit, wakeup)) return false;
            timer = wakeup.timer;
            if (wakeup.job != null) restartJobs.remove(wakeup.permit, wakeup.job);
        }
        if (timer != null) timer.cancel(false);
        wakeup.ready.cancel(false);
        if (wakeup.job != null) wakeup.job.result.cancel(false);
        return true;
    }

    long attachReplacement(RestartPermit permit, ActorRuntime.ActorRef<?> replacement,
            ActorRuntime.ActorRef<?> liveParent) {
        return attachReplacement(permit, replacement, liveParent, null);
    }

    private long attachReplacement(RestartPermit permit, ActorRuntime.ActorRef<?> replacement,
            ActorRuntime.ActorRef<?> liveParent, RestartJob job) {
        runtime.requireSupervisorShutdownAuthority("commit supervisor replacement");
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(replacement, "replacement");
        // Reject foreign/replayed permits before running a potentially
        // expensive external physical-release verifier.
        synchronized (lock) {
            if (!issued.contains(permit) || permit.used
                    || successorIds.containsKey(permit.oldNodeId)
                    || restartJobs.get(permit) != job) {
                throw new IllegalStateException("stale, foreign or reused restart permit");
            }
        }
        if (restartBlocker(permit.oldNodeId) != RestartBlocker.READY)
            throw new IllegalStateException("subtree not physically verified");
        if (replacement.generation() <= permit.oldGeneration)
            throw new IllegalStateException("replacement generation not newer");
        long actualParent = liveParent == null ? 1L : bridge.nodeId(liveParent);
        long expectedParent;
        final RootRestartPolicy policy;
        synchronized (lock) { policy = rootPolicies.get(permit.oldNodeId); }
        synchronized (lock) {
            expectedParent = successorIds.getOrDefault(
                    permit.oldParentId, permit.oldParentId);
            // Validation must precede mutation. A denied misparented
            // attempt must not consume the legitimate parent's permit.
            // Recheck after the external verifier and reserve atomically.
            if (controlFault.get() != null || !issued.contains(permit)
                    || permit.used || successorIds.containsKey(permit.oldNodeId)
                    || actualParent != expectedParent || restartJobs.get(permit) != job) {
                throw new IllegalStateException("stale, reused or misparented restart permit");
            }
            if (wakeups.containsKey(permit))
                throw new IllegalStateException("restart wakeup is still pending");
            if (policy != null) {
                // Early timing denial must leave the permit intact. If actor
                // attachment later fails, successor -1 keeps the old node
                // permanently fenced; no second attempt spends the budget.
                if (policy.group.retirementOnly)
                    throw new IllegalStateException("cohort retirement-only; replacement denied");
                if (policy.group.attaching)
                    throw new IllegalStateException("cohort replacement attachment in progress");
                policy.group.circuit.admitGeneration(policy.slot, replacement.generation(),
                        policy.group.clock.getAsLong());
                policy.group.attaching = true;
            }
            issued.remove(permit);
            // Reserve the successor slot BEFORE releasing lock. Until the new
            // registration commits, -1 means permanently fenced/incomplete.
            // No second permit may race in the gap between validation and attach.
            permit.used = true;
            successorIds.put(permit.oldNodeId, -1L);
        }
        try {
            long newNode = attach(replacement, liveParent);
            synchronized (lock) {
                successorIds.put(permit.oldNodeId, newNode);
                if (policy != null) {
                    rootPolicies.remove(permit.oldNodeId);
                    policy.plan = null;
                    policy.decidedAt = 0L;
                    rootPolicies.put(newNode, policy);
                }
            }
            return newNode;
        } catch (RuntimeException | Error failure) {
            if (policy != null) controlFault.compareAndSet(null, failure);
            throw failure;
        } finally {
            if (policy != null) {
                synchronized (lock) { policy.group.attaching = false; }
            }
        }
    }

    Throwable controlFault() {
        runtime.requireSupervisorShutdownAuthority("inspect supervisor CONTROL failure");
        return controlFault.get();
    }
}
