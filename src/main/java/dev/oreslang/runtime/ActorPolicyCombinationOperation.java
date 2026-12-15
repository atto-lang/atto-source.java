package dev.oreslang.runtime;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/**
 * HOST_ONLY bridge into the existing actor continuation lane. One exact
 * source receive owns the policy activation; the existing mailbox permit
 * remains suspended until all requested groups or terminal exhaustion.
 * Producer callbacks only enqueue a retirement continuation.
 */
final class ActorPolicyCombinationOperation {
    private final ActorRuntime runtime;
    private final ActorRuntime.ContinuationTarget target;
    private final ActorRuntime.CombinationTurnAuthority authority;
    private final PolicyCombinationWait wait;
    private final OresFuture<Void> completion = new OresFuture<>();
    private final Consumer<ChannelRuntime.PolicyCombinationProbe.Outcome> onGroup;
    private int remaining;

    private ActorPolicyCombinationOperation(ActorRuntime runtime,
            List<ChannelRuntime.ReadChannel<Long>> channels, int quorum,
            ReadyPolicyState.Config config, int capacity, OresTimers timers,
            int groups, Consumer<ChannelRuntime.PolicyCombinationProbe.Outcome> onGroup) {
        if (groups < 1 || groups > 64) throw new IllegalArgumentException("invalid group count");
        this.runtime = Objects.requireNonNull(runtime);
        this.target = runtime.captureCurrentContinuationTarget();
        this.authority = runtime.captureCombinationTurnAuthority();
        this.onGroup = Objects.requireNonNull(onGroup);
        this.remaining = groups;
        this.wait = new PolicyCombinationWait(channels, quorum, config, capacity, timers, authority);
    }

    static OresFuture<Void> start(ActorRuntime runtime,
            List<ChannelRuntime.ReadChannel<Long>> channels, int quorum,
            ReadyPolicyState.Config config, int capacity, OresTimers timers,
            int groups, Consumer<ChannelRuntime.PolicyCombinationProbe.Outcome> onGroup) {
        var operation = new ActorPolicyCombinationOperation(runtime, channels, quorum,
                config, capacity, timers, groups, onGroup);
        runtime.ownCurrentActorFuture(operation.completion);
        // Capture the existing exact receive permit rather than creating
        // another scheduler, mailbox or actor logical invocation.
        runtime.suspendCurrentUserMailboxUntil(operation.completion);
        operation.advance();
        return operation.completion;
    }

    private void advance() {
        if (completion.isDone()) return;
        try {
            authority.check();
            // Bounded immediate groups; no per-arm or per-group task.
            while (remaining > 0) {
                var step = wait.pump();
                if (step.outcome().kind() == ChannelRuntime.PolicyCombinationProbe.Kind.MISS) {
                    // This owns the readiness Future through physical
                    // notification drain; STOP cancels only this receipt.
                    runtime.enqueueCountedRoundRetirement(step.readiness(), target, this::advance);
                    return;
                }
                authority.check();
                onGroup.accept(step.outcome());
                remaining--;
                if (step.outcome().kind() == ChannelRuntime.PolicyCombinationProbe.Kind.EXHAUSTED)
                    remaining = 0;
            }
            wait.close();
            completion.completeFromRuntime(null);
        } catch (CancellationException cancelled) {
            wait.close();
            completion.cancel(false);
        } catch (RuntimeException | Error failure) {
            wait.close();
            completion.failFromRuntime(failure);
        }
    }
}
