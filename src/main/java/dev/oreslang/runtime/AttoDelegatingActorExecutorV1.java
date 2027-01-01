package dev.oreslang.runtime;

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

    @Override public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String type) {
        return delegate.upgradeIdentity(type);
    }

    @Override public ActorRuntime.CrossBackendImageIds crossBackendImageIds(String type) {
        return delegate.crossBackendImageIds(type);
    }

    /** Final so that a subclass cannot miss actors that start with values: override the form below. */
    @Override public final ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context) throws Exception {
        return initializeActor(type, context, Map.of());
    }

    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context, Map<String, Long> startup) throws Exception {
        return delegate.initializeActor(type, context, startup);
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
}
