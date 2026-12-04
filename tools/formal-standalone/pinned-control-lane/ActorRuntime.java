package dev.oreslang.runtime;

/** Standalone test stub: only the lane's identity/notice/attempt vocabulary. */
final class ActorRuntime {
    record ActorId(int value) { }
    record ActorFailureNotice(ActorId actor, long generation, long sequence) { }
    record ActorRef<M>(ActorId id, long generation) { }
    enum RootControlEffectKind { STOP, RESTART, ESCALATE, LEGACY_POLICY_UNKNOWN }
    enum RootControlDecision { ACKNOWLEDGE, STOP, RESTART, ESCALATE }
    static final class RootControlEffectAttempt {
        private final RootControlEffectKind kind;
        final ManagedRestartAdmission<ActorRef<?>> managedRestart = new ManagedRestartAdmission<>();
        RootControlEffectAttempt(RootControlEffectKind kind) { this.kind = kind; }
        RootControlEffectKind kind() { return kind; }
    }
}
