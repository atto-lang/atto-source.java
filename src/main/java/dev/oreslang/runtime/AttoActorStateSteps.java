package dev.oreslang.runtime;

/**
 * Actor state that can undo its running step (atto-spec chapter 18, "Commit").
 * It undoes which value or object a field holds. {@link StepUndo} undoes a change
 * inside an object, and learns from here which objects the state holds.
 * Used on the owning actor's turn only.
 */
public interface AttoActorStateSteps {
    /** From now on {@link #rollbackStep} undoes every write since the last {@link #commitStep}. */
    void trackSteps(StepUndo undo);
    /** Whether the running step has written anything. */
    boolean stepChanged();
    void commitStep();
    void rollbackStep();
}
