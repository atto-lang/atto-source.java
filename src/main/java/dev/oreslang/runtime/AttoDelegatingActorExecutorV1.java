package dev.oreslang.runtime;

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

    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context) throws Exception {
        return delegate.initializeActor(type, context);
    }

    /** Without startup fields the shorter form runs, so a subclass overriding only that one still sees it. */
    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
            String type, ActorRuntime.ActorContext<Object> context,
            java.util.Map<String, Long> startup) throws Exception {
        return startup.isEmpty() ? initializeActor(type, context)
                : delegate.initializeActor(type, context, startup);
    }

    @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                       ActorRuntime.ActorInboxMail<Object> mail,
                                       ActorRuntime.ActorContext<Object> context) throws Exception {
        delegate.receiveActor(type, state, mail, context);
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
}
