package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorExecutionEffectsMirV1;
import dev.oreslang.compiler.ActorExecutionEffectsMirV1.Lane;
import dev.oreslang.compiler.ActorExecutionEffectsMirV1.Op;

/** Actor-local admission substrate; callers must settle physical work before ending a turn. */
final class ActorExecutionLaneGateV1 {
    enum Phase { RUNNING, FENCED, RETIRED }
    static final class Turn {
        private final Lane lane;
        private Turn(Lane lane) { this.lane = lane; }
    }
    static final class Effect {
        private Effect() { }
    }
    private Phase phase = Phase.RUNNING;
    private Turn active;
    private Effect outstanding;
    synchronized Turn begin(Lane lane) {
        if (active != null || !allows(lane)) return null;
        active = new Turn(lane);
        return active;
    }
    private boolean allows(Lane lane) {
        return (phase == Phase.RUNNING && lane == Lane.DATA)
                || (phase == Phase.FENCED && lane == Lane.CLEANUP);
    }
    synchronized Effect admit(Turn turn, Op op) {
        if (turn == null || turn != active || outstanding != null || !allows(turn.lane)
                || op == null || !ActorExecutionEffectsMirV1.permits(turn.lane, op)) return null;
        outstanding = new Effect();
        return outstanding;
    }
    synchronized boolean settle(Turn turn, Effect effect) {
        if (turn == null || turn != active || effect == null || effect != outstanding) return false;
        outstanding = null;
        return true;
    }
    synchronized boolean end(Turn turn) {
        if (turn == null || turn != active || outstanding != null) return false;
        active = null;
        return true;
    }
    synchronized boolean fence() {
        if (phase != Phase.RUNNING) return false;
        phase = Phase.FENCED;
        return true;
    }
    /** Only local gate quiescence. External I/O, arena and scheduler debt must be checked separately. */
    synchronized boolean retireLocalGate() {
        if (phase != Phase.FENCED || active != null || outstanding != null) return false;
        phase = Phase.RETIRED;
        return true;
    }
}
