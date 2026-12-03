package dev.oreslang.runtime;

/** Local evidence that no replacement construction was admitted, not a host side-effect audit. */
public enum ManagedRestartConstructionFailure {
    FACTORY_REJECTED,
    RUNTIME_SEALED,
    ACTOR_CAPACITY
}
