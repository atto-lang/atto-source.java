package dev.oreslang.runtime;

/**
 * Actor state that can undo its running step (atto-spec chapter 18, "Commit").
 * It undoes which value or object a field holds, not a change inside an object.
 * Used on the owning actor's turn only.
 */
public interface AttoActorStateSteps {
    /** From now on {@link #rollbackStep} undoes every write since the last {@link #commitStep}. */
    void trackSteps();
    /** Whether the running step has written anything. */
    boolean stepChanged();
    void commitStep();
    void rollbackStep();
}
