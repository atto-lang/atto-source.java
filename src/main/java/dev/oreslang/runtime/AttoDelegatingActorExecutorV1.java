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

    @Override public ActorRuntime.ActorOwnedGuestState initializeActorWithArgs(
            String type, ActorRuntime.ActorContext<Object> context,
            java.util.List<Object> arguments) throws Exception {
        // Without arguments this is the ordinary start, which a subclass may
        // have replaced, for example to load the state a previous owner saved.
        return arguments.isEmpty() ? initializeActor(type, context)
                : delegate.initializeActorWithArgs(type, context, arguments);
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
