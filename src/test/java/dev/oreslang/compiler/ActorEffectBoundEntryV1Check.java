package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.ActorExecutionEffectsMirV1.*;
import static dev.oreslang.compiler.ActorEffectBoundEntryV1.*;

public final class ActorEffectBoundEntryV1Check {
    private ActorEffectBoundEntryV1Check() { }
    public static void main(String[] args) {
        Object r = new Object(), a = new Object();
        Object foreignR = new Object(), foreignA = new Object();
        Program pure = new Program(List.of(new Routine(List.of(new Instruction(Op.RETURN, -1)))));
        Program send = new Program(List.of(new Routine(List.of(new Instruction(Op.SEND, -1)))));
        try { certify(send, 0, Lane.CLEANUP); throw new AssertionError("unsafe certificate"); }
        catch (IllegalArgumentException expected) { }
        int count = 0, accepted = 0;
        for (Lane lane : Lane.values()) for (Domain domain : Domain.values()) {
            Entry entry = certify(pure, 0, lane);
            Binding binding = bind(entry, new Scope(r, a, 1, domain));
            for (Object rr : new Object[]{r, foreignR})
            for (Object aa : new Object[]{a, foreignA})
            for (long g : new long[]{1, 2})
            for (Domain d : Domain.values())
            for (Domain carrier : Domain.values())
            for (Lane grant : Lane.values())
            for (Phase phase : Phase.values())
            for (boolean debt : new boolean[]{false, true}) {
                boolean expected = rr == r && aa == a && g == 1 && d == domain &&
                    carrier == domain && grant == lane && phase != Phase.RETIRED &&
                    (lane == Lane.CLEANUP ? debt : phase == Phase.RUNNING);
                boolean got = admits(binding, new Scope(rr, aa, g, d), carrier, grant, phase, debt);
                if (got != expected) throw new AssertionError("admission mismatch");
                count++; if (got) accepted++;
            }
        }
        if (accepted != 18 || count != 11664) throw new AssertionError("coverage " + count + "/" + accepted);
        System.out.println("cases=" + count + " accepted=" + accepted + " denied=" + (count - accepted));
    }
}
