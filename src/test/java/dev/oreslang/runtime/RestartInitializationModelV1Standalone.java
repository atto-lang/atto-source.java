package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.HashSet;

/** Bounded specification of restart attachment versus readiness observation.
 * This explores abstract events, not ActorRuntime code or its memory model. */
final class RestartInitializationModelV1Standalone {
    enum Phase { SCHEDULED, CLAIMED, ACTIVATING, RECEIPT, REJECTED, CANCELLED }
    enum Barrier { NONE, PENDING, READY, FAILED }
    enum Observer { PENDING, READY, FAILED }
    enum Event { CLAIM, CANCEL_JOB, REJECT, ACTIVATE, ATTACH_RECEIPT,
        INIT_READY, INIT_FAILED, CANCEL_OBSERVER }
    enum Mutant { NONE, EARLY_SUCCESS, SWALLOWED_FAILURE, LOST_CANCELLATION,
        OBSERVER_CANCEL, CANCEL_AFTER_CLAIM }
    record State(Phase phase, Barrier barrier, Observer observer) { }
    record Result(int states, int transitions, int violations) { }

    static State step(State s, Event e, Mutant m) {
        return switch (e) {
            case CLAIM -> s.phase == Phase.SCHEDULED
                    ? new State(Phase.CLAIMED, Barrier.NONE, Observer.PENDING) : null;
            case CANCEL_JOB -> s.phase == Phase.SCHEDULED
                    ? new State(Phase.CANCELLED, Barrier.NONE,
                        m == Mutant.LOST_CANCELLATION ? Observer.PENDING : Observer.FAILED)
                    : m == Mutant.CANCEL_AFTER_CLAIM && s.phase == Phase.CLAIMED
                        ? new State(Phase.CANCELLED, Barrier.NONE, Observer.PENDING) : s;
            case REJECT -> s.phase == Phase.SCHEDULED || s.phase == Phase.CLAIMED
                    ? new State(Phase.REJECTED, Barrier.NONE, Observer.FAILED) : null;
            case ACTIVATE -> s.phase == Phase.CLAIMED
                    ? new State(Phase.ACTIVATING, Barrier.PENDING, Observer.PENDING) : null;
            case ATTACH_RECEIPT -> s.phase == Phase.ACTIVATING
                    ? new State(Phase.RECEIPT, s.barrier,
                        m == Mutant.EARLY_SUCCESS ? Observer.READY : s.observer) : null;
            case INIT_READY -> s.barrier == Barrier.PENDING
                    ? new State(s.phase, Barrier.READY, Observer.READY) : null;
            case INIT_FAILED -> s.barrier == Barrier.PENDING
                    ? new State(s.phase, Barrier.FAILED,
                        m == Mutant.SWALLOWED_FAILURE ? Observer.PENDING : Observer.FAILED) : null;
            case CANCEL_OBSERVER -> m == Mutant.OBSERVER_CANCEL && s.observer == Observer.PENDING
                    ? new State(s.phase, s.barrier, Observer.FAILED) : s;
        };
    }

    static boolean invariant(State s) {
        boolean activated = s.phase == Phase.ACTIVATING || s.phase == Phase.RECEIPT;
        if (activated != (s.barrier != Barrier.NONE)) return false;
        if ((s.observer == Observer.READY) != (s.barrier == Barrier.READY)) return false;
        boolean failed = s.phase == Phase.REJECTED || s.phase == Phase.CANCELLED
                || s.barrier == Barrier.FAILED;
        return (s.observer == Observer.FAILED) == failed;
    }

    static boolean transitionInvariant(State before, Event event, State after) {
        if (event == Event.CANCEL_OBSERVER && !before.equals(after)) return false;
        if (event == Event.CANCEL_JOB && before.phase != Phase.SCHEDULED
                && !before.equals(after)) return false;
        if (before.observer != Observer.PENDING && before.observer != after.observer)
            return false;
        return true;
    }

    static Result explore(Mutant mutant) {
        var seen = new HashSet<State>();
        var queue = new ArrayDeque<State>();
        var initial = new State(Phase.SCHEDULED, Barrier.NONE, Observer.PENDING);
        seen.add(initial);
        queue.add(initial);
        int transitions = 0;
        int violations = 0;
        while (!queue.isEmpty()) {
            State s = queue.removeFirst();
            for (Event event : Event.values()) {
                State t = step(s, event, mutant);
                if (t == null) continue;
                transitions++;
                if (!invariant(t) || !transitionInvariant(s, event, t)) {
                    violations++;
                    continue;
                }
                if (seen.add(t)) queue.addLast(t);
            }
        }
        return new Result(seen.size(), transitions, violations);
    }

    public static void main(String[] args) {
        Result good = explore(Mutant.NONE);
        if (good.violations != 0) throw new AssertionError(good);
        int detected = 0;
        for (Mutant mutant : Mutant.values()) {
            if (mutant == Mutant.NONE) continue;
            if (explore(mutant).violations == 0) throw new AssertionError(mutant);
            detected++;
        }
        System.out.printf("PASS RESTART_INIT_MODEL states=%d transitions=%d violations=%d mutants=%d%n",
                good.states, good.transitions, good.violations, detected);
    }
}
