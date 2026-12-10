package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ActorExecutionEffectsMirV1.*;

public final class ActorExecutionEffectsMirV1Check {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static Instruction ins(Op op) { return new Instruction(op, -1); }
    private static Instruction call(int target) { return new Instruction(Op.CALL, target); }
    private static boolean expected(Lane lane, Op op) {
        String common = "PURE RETURN";
        String data = "SEND PULL SPAWN WRITE_STATE NEW_IO RELEASE_LOAN RELEASE_PIN SETTLE_IO DROP_LOCAL";
        String control = "FENCE_CHILD RESTART_CHILD PUBLISH_COHORT";
        String cleanup = "RELEASE_LOAN RELEASE_PIN SETTLE_IO DROP_LOCAL";
        String allowed = common + " " + switch (lane) { case DATA -> data; case CONTROL -> control; case CLEANUP -> cleanup; };
        return List.of(allowed.split(" ")).contains(op.name());
    }
    public static void main(String[] args) {
        int cases = 0;
        for (Lane lane : Lane.values()) for (Op a : Op.values()) for (Op b : Op.values()) {
            if (a == Op.CALL || b == Op.CALL) continue;
            for (int shape = 0; shape < 8; shape++) {
                List<Instruction> root = new ArrayList<>(List.of(ins(a)));
                List<Instruction> child = new ArrayList<>(List.of(ins(b)));
                if ((shape & 1) != 0) root.add(call(1));
                if ((shape & 2) != 0) child.add(call(0));
                if ((shape & 4) != 0) child.add(call(2));
                Program p = new Program(List.of(new Routine(root), new Routine(child), new Routine(List.of(call(1)))));
                boolean want = expected(lane,a) && ((shape & 1) == 0 || expected(lane,b));
                check(verify(p,0,lane) == want); cases++;
            }
        }
        for (Lane lane : Lane.values()) {
            check(!verify(new Program(List.of(new Routine(List.of(call(1))))),0,lane));
            check(!verify(new Program(List.of(new Routine(List.of(call(-1))))),0,lane));
            check(!verify(new Program(List.of()),0,lane));
            check(!verify(new Program(java.util.Collections.nCopies(4097,new Routine(List.of()))),0,lane));
            check(!verify(new Program(List.of(new Routine(java.util.Collections.nCopies(65537,ins(Op.PURE))))),0,lane));
            check(verify(new Program(List.of(new Routine(java.util.Collections.nCopies(65536,ins(Op.PURE))))),0,lane));
            List<Instruction> mutable = new ArrayList<>(List.of(ins(Op.PURE)));
            Routine snapshot = new Routine(mutable); mutable.add(ins(Op.UNKNOWN));
            check(verify(new Program(List.of(snapshot)),0,lane)); cases += 7;
        }
        System.out.println("PASS effect graph cases=" + cases);
    }
}
