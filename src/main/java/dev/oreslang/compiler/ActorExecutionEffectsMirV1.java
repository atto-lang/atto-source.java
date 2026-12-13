package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;

/** Closed, compiler-owned pre-backend effect graph. No live authority is minted. */
public final class ActorExecutionEffectsMirV1 {
    private ActorExecutionEffectsMirV1() { }
    public enum Lane { DATA, CONTROL, CLEANUP }
    public enum Op {
        PURE, RETURN, CALL, INDIRECT_CALL, UNKNOWN,
        SEND, PULL, SPAWN, WRITE_STATE, NEW_IO,
        FENCE_CHILD, RESTART_CHILD, PUBLISH_COHORT,
        RELEASE_LOAN, RELEASE_PIN, SETTLE_IO, DROP_LOCAL
    }
    public record Instruction(Op op, int target) {
        public Instruction {
            Objects.requireNonNull(op);
            if (op != Op.CALL && target != -1) throw new IllegalArgumentException("non-call target");
        }
    }
    public record Routine(List<Instruction> instructions) {
        public Routine { instructions = List.copyOf(instructions); }
    }
    public record Program(List<Routine> routines) {
        public Program { routines = List.copyOf(routines); }
    }
    public static boolean permits(Lane lane, Op op) {
        Objects.requireNonNull(lane); Objects.requireNonNull(op);
        return switch (op) {
            case PURE, RETURN -> true;
            case CALL, INDIRECT_CALL, UNKNOWN -> false;
            case SEND, PULL, SPAWN, WRITE_STATE, NEW_IO -> lane == Lane.DATA;
            case FENCE_CHILD, RESTART_CHILD, PUBLISH_COHORT -> lane == Lane.CONTROL;
            case RELEASE_LOAN, RELEASE_PIN, SETTLE_IO, DROP_LOCAL -> lane != Lane.CONTROL;
        };
    }
    /** Every reachable direct callee is checked under the original lane, even in cycles. */
    public static boolean verify(Program program, int entry, Lane lane) {
        Objects.requireNonNull(program); Objects.requireNonNull(lane);
        List<Routine> routines = program.routines();
        int size = routines.size();
        if (size > 4096 || entry < 0 || entry >= size) return false;
        boolean[] seen = new boolean[size];
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        pending.add(entry); seen[entry] = true;
        int remaining = 65536;
        while (!pending.isEmpty()) {
            for (Instruction instruction : routines.get(pending.remove()).instructions()) {
                if (remaining-- == 0) return false;
                if (instruction.op() == Op.CALL) {
                    int target = instruction.target();
                    if (target < 0 || target >= size) return false;
                    if (!seen[target]) { seen[target] = true; pending.add(target); }
                } else if (!permits(lane, instruction.op())) return false;
            }
        }
        return true;
    }
}
