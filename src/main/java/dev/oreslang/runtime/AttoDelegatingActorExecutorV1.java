package dev.oreslang.runtime;

import java.util.List;
import java.util.Map;

/**
 * An executor that behaves exactly like {@code delegate}. Subclasses override
 * only how one incarnation begins, ends or is observed.
 */
abstract class AttoDelegatingActorExecutorV1 implements ActorRuntime.ActorCodeExecutor {
    final ActorRuntime.ActorCodeExecutor delegate;

    AttoDelegatingActorExecutorV1(ActorRuntime.ActorCodeExecutor delegate) { this.delegate = delegate; }

    @Override public SharedCodeImageStore.CodeImage codeImage() { return delegate.codeImage(); }

    @Override public boolean servesUnaryHttp(String type) { return delegate.servesUnaryHttp(type); }

    @Override public boolean lacksStorage(String type) { return delegate.lacksStorage(type); }

    @Override public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String type) {
        return delegate.upgradeIdentity(type);
    }

    @Override public ActorRuntime.CrossBackendImageIds crossBackendImageIds(String type) {
        return delegate.crossBackendImageIds(type);
    }

    /** Any way of starting the wrapped actor: bare, with positional arguments or with named fields. */
    @FunctionalInterface
    interface Start {
        ActorRuntime.ActorOwnedGuestState on(ActorRuntime.ActorCodeExecutor executor) throws Exception;
    }

    /** The one start path. A subclass that changes how an actor begins overrides only this. */
    ActorRuntime.ActorOwnedGuestState begin(
            String type, ActorRuntime.ActorContext<Object> context, Start start) throws Exception {
        return start.on(delegate);
    }

    @Override public final ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context) throws Exception {
        return begin(type, context, executor -> executor.initializeActor(type, context));
    }

    @Override public final ActorRuntime.ActorOwnedGuestState initializeActorWithArgs(
            String type, ActorRuntime.ActorContext<Object> context, List<Object> arguments) throws Exception {
        return begin(type, context, executor -> executor.initializeActorWithArgs(type, context, arguments));
    }

    @Override public final ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context, Map<String, Long> startup) throws Exception {
        return begin(type, context, executor -> executor.initializeActor(type, context, startup));
    }

    @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                       ActorRuntime.ActorInboxMail<Object> mail,
                                       ActorRuntime.ActorContext<Object> context) throws Exception {
        delegate.receiveActor(type, state, mail, context);
    }

    @Override public void receiveFinished(String type, ActorRuntime.ActorOwnedGuestState state,
                                          ActorRuntime.ActorContext<Object> context) throws Exception {
        delegate.receiveFinished(type, state, context);
    }

    @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                        ActorRuntime.ActorContext<Object> context) throws Exception {
        delegate.tearDownActor(type, state, context);
    }

    @Override public void onChildFailure(String type, ActorRuntime.ActorOwnedGuestState state,
                                         ActorRuntime.ActorFailureNotice notice,
                                         ActorRuntime.ActorContext<Object> context) throws Exception {
        delegate.onChildFailure(type, state, notice, context);
    }

    @Override public byte[] snapshotActorState(String type, ActorRuntime.ActorOwnedGuestState state,
                                               ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.snapshotActorState(type, state, context);
    }

    @Override public boolean acceptsMessage(String type, Object message) {
        return delegate.acceptsMessage(type, message);
    }

    @Override public Object messageFor(String type, Object message) {
        return delegate.messageFor(type, message);
    }

    @Override public boolean readsRequest(String type, Object packet) { return delegate.readsRequest(type, packet); }

    @Override public String checkpointStateDescriptor(String type, byte[] snapshot) {
        return delegate.checkpointStateDescriptor(type, snapshot);
    }

    @Override public java.util.List<String> stateFieldsWithReferences(String type) {
        return delegate.stateFieldsWithReferences(type);
    }

    @Override public ActorRuntime.ActorOwnedGuestState restoreActorState(
            String type, byte[] snapshot, ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.restoreActorState(type, snapshot, context);
    }

    @Override public ActorRuntime.ActorOwnedGuestState migrateActorState(
            String type, String fromStateDescriptor, byte[] snapshot,
            ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.migrateActorState(type, fromStateDescriptor, snapshot, context);
    }

    @Override public byte[] downgradeActorState(
            String type, String toStateDescriptor, byte[] snapshot,
            ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.downgradeActorState(type, toStateDescriptor, snapshot, context);
    }

    @Override public Object committedState(String type, ActorRuntime.ActorOwnedGuestState state) {
        return delegate.committedState(type, state);
    }

    @Override public ActorRuntime.ActorOwnedGuestState restartActor(
            String type, Object committed, ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.restartActor(type, committed, context);
    }

    @Override public void reportFailure(String type, Throwable failure, boolean restarts) {
        delegate.reportFailure(type, failure, restarts);
    }

    @Override public void reportCleanupFailure(String type, Throwable failure) {
        delegate.reportCleanupFailure(type, failure);
    }

    @Override public OresFuture<?> startHook(String type, ActorRuntime.ActorOwnedGuestState state) {
        return delegate.startHook(type, state);
    }

    @Override public void startHookDone(String type, ActorRuntime.ActorOwnedGuestState state) {
        delegate.startHookDone(type, state);
    }

    @Override public boolean tearDownWaits(String type) { return delegate.tearDownWaits(type); }

    @Override public boolean hasTearDown(String type) { return delegate.hasTearDown(type); }

    @Override public OresFuture<?> startTearDown(
            String type, ActorRuntime.ActorOwnedGuestState state, ActorRuntime.ActorContext<Object> context) {
        return delegate.startTearDown(type, state, context);
    }

    @Override public void trialKeeps(String type, ActorRuntime.ActorCodeExecutor earlier) {
        delegate.trialKeeps(type, earlier);
    }

    @Override public void wentBack(String type, ActorRuntime.ActorCodeExecutor earlier, Throwable cause, long lostChanges) {
        delegate.wentBack(type, earlier, cause, lostChanges);
    }

    @Override public void keepsNoState(String type) { delegate.keepsNoState(type); }

    @Override public void lostMail(String type, long messages) { delegate.lostMail(type, messages); }

    @Override public boolean isPanic(Throwable failure) {
        return delegate.isPanic(failure);
    }
}
