package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded graph driver. A root scheduler task owns input; actor carriers
 * own the real receive and emit continuations. */
public final class SourceActorPipe implements OresScheduler.CleanupAwareTask<SourceActorPipe.Outcome> {
    public record Failure(int stage, String message) {}
    public record Outcome(long admitted, long emitted, Failure failure) {}
    private enum Phase { READY, INPUT, SEND, DRAIN, FLUSH, ABORT, ABORT_FLUSH, DONE }
    private static final Failure SUCCESS = new Failure(-1, "completed");

    private final OresContext context;
    private final List<ActorRuntime.ActorRef<Object>> actors;
    private final ActorRuntime.SourcePipeIngress ingress;
    private final AtomicReference<Failure> firstFailure = new AtomicReference<>();
    private final OresFuture<Void> failureSignal = new OresFuture<>();
    private final List<OresFuture.RuntimeWaiterRegistration<Void>> stageObservers = new ArrayList<>();
    private TaskHandle<Outcome> task;
    private SourceStdin.Reader reader;
    private boolean inputOwned = true;
    private Phase phase = Phase.READY;
    private int index;
    private long admitted;
    private OresFuture<?> pending;
    private OresFuture.RuntimeWaiterRegistration<?> pendingObserver;
    private OresFuture.RuntimeWaiterRegistration<Void> failureObserver;
    private boolean cancelPending;

    public SourceActorPipe(OresContext context, List<ActorRuntime.ActorRef<Object>> actors,
                           List<Boolean> buffered) {
        this.context = context;
        this.actors = List.copyOf(actors);
        context.requireCapability(IsolatePolicy.Capability.STDIN, "actor pipe input");
        context.requireCapability(IsolatePolicy.Capability.STDOUT, "actor pipe output");
        context.sourceStdin().beginStream(this);
        try {
            ingress = context.actors().claimSourcePipe(this.actors, buffered);
        } catch (RuntimeException | Error failure) {
            closeInput();
            throw failure;
        }
        try {
            for (int i = 0; i < actors.size(); i++) {
                int stage = i;
                stageObservers.add(actors.get(i).done().whenCompleteRuntimeCancellable((ignored, failure) ->
                        signalFailure(new Failure(stage, actors.get(stage).terminalFailureNotice()
                                .map(notice -> notice.failureKind() + ": " + notice.diagnosticType())
                                .orElse(failure == null ? "stage stopped before graph drain"
                                        : "actor stage failed")))));
            }
            task = context.vm().rootScheduler().startTracked(this);
        } catch (RuntimeException | Error failure) {
            closeInput();
            detachStages();
            ingress.retire(true);
            throw failure;
        }
    }

    public OresFuture<TaskHandle.TaskOutcome<Outcome>> done() { return task.getDone(); }

    /**
     * A scheduler admission rejection or fatal driver failure may bypass the
     * normal resume loop. Only the owning source task invokes this fallback,
     * after the driver has physically departed.
     */
    public OresFuture<Void> retireFailedDriver() {
        if (!done().isDone()) throw new IllegalStateException("pipe driver is still active");
        clearPending(true);
        closeInput();
        detachStages();
        ingress.retire(true);
        OresFuture<Void> retired = new OresFuture<>();
        var remaining = new java.util.concurrent.atomic.AtomicInteger(actors.size());
        for (var actor : actors) actor.done().whenCompleteRuntime((ignored, failure) -> {
            if (remaining.decrementAndGet() == 0) retired.completeFromRuntime(null);
        });
        return retired;
    }

    public void abort() {
        signalFailure(new Failure(-1, "source graph cancelled"));
    }

    private void signalFailure(Failure failure) {
        if (firstFailure.compareAndSet(null, failure)) failureSignal.completeFromRuntime(null);
    }

    private void closeInput() {
        if (reader != null) {
            reader.close();
            reader = null;
        }
        if (inputOwned) {
            context.sourceStdin().endStream(this);
            inputOwned = false;
        }
    }

    private void detachStages() {
        for (var observer : stageObservers) observer.detach();
        stageObservers.clear();
    }

    private void clearPending(boolean cancel) {
        if (pendingObserver != null) pendingObserver.detach();
        if (failureObserver != null) failureObserver.detach();
        if (cancel && cancelPending && pending != null) pending.cancel(false);
        pendingObserver = null;
        failureObserver = null;
        pending = null;
    }

    private OresScheduler.Step<Outcome> waitFor(OresFuture<?> operation, boolean owned) {
        pending = operation;
        cancelPending = owned;
        OresFuture<Void> wake = new OresFuture<>();
        pendingObserver = operation.whenCompleteRuntimeCancellable((value, failure) -> {
            if (failure == null) wake.completeFromRuntime(null);
            else wake.failFromRuntime(OresFuture.unwrap(failure));
        });
        failureObserver = failureSignal.whenCompleteRuntimeCancellable((value, failure) ->
                wake.completeFromRuntime(null));
        return new OresScheduler.Await<>(wake);
    }

    @Override
    public OresScheduler.Step<Outcome> resume(OresScheduler.Resume resume) {
        if (phase == Phase.ABORT) return joinAbort();
        if (phase == Phase.ABORT_FLUSH) {
            phase = Phase.DONE;
            return new OresScheduler.Done<>(new Outcome(admitted, ingress.outputCount(), firstFailure.get()));
        }
        if (phase == Phase.DONE) throw new IllegalStateException("stale actor pipe resume");
        try {
            if (resume.failure() != null)
                signalFailure(new Failure(index, "actor pipe operation failed: " + resume.failure().getClass().getSimpleName()));
            boolean failed = firstFailure.get() != null;
            clearPending(failed);
            if (failed) return beginAbort();
            switch (phase) {
                case READY -> {
                    if (!resume.initial()) index++;
                    if (index < actors.size()) return waitFor(actors.get(index).ready(), false);
                    phase = Phase.INPUT;
                    index = 0;
                }
                case SEND -> {
                    admitted = Math.incrementExact(admitted);
                    phase = Phase.INPUT;
                }
                case DRAIN -> {
                    index++;
                    if (index < actors.size()) return waitFor(actors.get(index).drain(), false);
                    phase = Phase.FLUSH;
                    return waitFor(context.asyncStdio().flushAsync(), false);
                }
                case FLUSH -> {
                    if (!firstFailure.compareAndSet(null, SUCCESS)) return beginAbort();
                    detachStages();
                    ingress.retire(false);
                    phase = Phase.DONE;
                    return new OresScheduler.Done<>(new Outcome(admitted, ingress.outputCount(), null));
                }
                default -> { }
            }
            if (reader == null) reader = context.sourceStdin().beginRead(this);
            SourceStdin.Offer offer = reader.poll();
            if (offer == null) return waitFor(context.vm().nextInputTick(), true);
            reader.commit();
            reader = null;
            if (offer.error() != null) {
                signalFailure(new Failure(-1, "invalid or unreadable stdin line"));
                return beginAbort();
            }
            if (offer.text() == null) {
                closeInput();
                phase = Phase.DRAIN;
                index = 0;
                return waitFor(actors.getFirst().drain(), false);
            }
            phase = Phase.SEND;
            return waitFor(ingress.sendRoot(offer.text()), true);
        } catch (RuntimeException failure) {
            signalFailure(new Failure(index, "actor pipe operation failed: " + failure.getClass().getSimpleName()));
            return beginAbort();
        }
    }

    private OresScheduler.Step<Outcome> beginAbort() {
        clearPending(true);
        closeInput();
        detachStages();
        ingress.retire(true);
        phase = Phase.ABORT;
        index = 0;
        return joinAbort();
    }

    private OresScheduler.Step<Outcome> joinAbort() {
        while (index < actors.size()) {
            var done = actors.get(index++).done();
            if (!done.isDone()) return new OresScheduler.Await<>(done);
        }
        phase = Phase.ABORT_FLUSH;
        // All actor writes have settled at their physical retirement barrier;
        // drain the already admitted sink prefix before publishing failure.
        try {
            return new OresScheduler.Await<>(context.asyncStdio().flushAsync());
        } catch (RuntimeException sinkFailure) {
            phase = Phase.DONE;
            return new OresScheduler.Done<>(new Outcome(admitted, ingress.outputCount(), firstFailure.get()));
        }
    }
}
