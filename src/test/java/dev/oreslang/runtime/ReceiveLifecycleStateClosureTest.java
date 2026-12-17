package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Finite-state edge coverage with two concrete history representatives per state.
 * The abstract product model is closed under every operation. This test does not
 * establish implementation history independence or concurrent refinement.
 */
final class ReceiveLifecycleStateClosureTest {
    private enum Phase { RUNNING, SUSPENDED, RETIRED }
    private enum Op { SUSPEND, FINISH, COMPLETE, CANCEL }

    private static Phase next(Phase phase, Op op) {
        return switch (op) {
            case SUSPEND -> phase == Phase.RUNNING ? Phase.SUSPENDED : null;
            case FINISH -> phase == Phase.RUNNING ? Phase.RETIRED : null;
            case COMPLETE -> phase == Phase.SUSPENDED ? Phase.RETIRED : null;
            case CANCEL -> Phase.RETIRED;
        };
    }

    private static void apply(ActorReceiveInvocation invocation, Op op) {
        switch (op) {
            case SUSPEND -> invocation.suspendAfterHandlerExit();
            case FINISH -> invocation.finish();
            case COMPLETE -> invocation.completeSuspended();
            case CANCEL -> invocation.cancelAfterFailure();
        }
    }

    private static void verify(ActorFrameArena arena, ActorReceiveInvocation[] roots,
                               Phase[] expected, String label) {
        int live = 0;
        for (int i = 0; i < roots.length; i++) {
            assertEquals(expected[i] == Phase.SUSPENDED, roots[i].suspended(), label);
            assertEquals(expected[i] == Phase.RETIRED, roots[i].retired(), label);
            if (expected[i] != Phase.RETIRED) live++;
        }
        assertEquals(live, arena.liveFrames(), label);
        assertEquals(live * ActorReceiveInvocation.ROOT_BYTES, arena.usedBytes(), label);
        assertFalse(arena.isPoisoned(), label);
    }

    @Test
    void everyThreeRootAbstractEdgeWithTwoHistoryRepresentatives() {
        int edges = 0;
        int denied = 0;
        for (Phase a : Phase.values()) {
            for (Phase b : Phase.values()) {
                for (Phase c : Phase.values()) {
                    for (int history = 0; history < 2; history++) {
                        for (int target = 0; target < 3; target++) {
                            for (Op op : Op.values()) {
                                var owner = ExecutionContext.actor(99, 1, 25, 17, 1, 0, 0);
                                var arena = new ActorFrameArena(owner.allocationDomain(),
                                        3, 3 * ActorReceiveInvocation.ROOT_BYTES);
                                var roots = new ActorReceiveInvocation[] {
                                        ActorReceiveInvocation.begin(arena),
                                        ActorReceiveInvocation.begin(arena),
                                        ActorReceiveInvocation.begin(arena)
                                };
                                var expected = new Phase[] {a, b, c};
                                for (int k = 0; k < 3; k++) {
                                    int i = history == 0 ? k : 2 - k;
                                    if (expected[i] == Phase.SUSPENDED) {
                                        roots[i].suspendAfterHandlerExit();
                                    } else if (expected[i] == Phase.RETIRED) {
                                        if (history == 0) roots[i].finish();
                                        else {
                                            roots[i].suspendAfterHandlerExit();
                                            roots[i].completeSuspended();
                                        }
                                    }
                                }
                                String label = a + "/" + b + "/" + c + " history="
                                        + history + " target=" + target + " op=" + op;
                                verify(arena, roots, expected, label + " before");
                                Phase destination = next(expected[target], op);
                                var selected = roots[target];
                                if (destination == null) {
                                    assertThrows(IllegalStateException.class,
                                            () -> apply(selected, op), label);
                                    denied++;
                                } else {
                                    apply(selected, op);
                                    expected[target] = destination;
                                }
                                verify(arena, roots, expected, label + " after");
                                for (var root : roots) root.cancelAfterFailure();
                                assertEquals(0, arena.liveFrames(), label);
                                assertEquals(0, arena.usedBytes(), label);
                                arena.retireQuiesced();
                                edges++;
                            }
                        }
                    }
                }
            }
        }
        assertEquals(648, edges);
        assertEquals(324, denied);
        System.out.println("RECEIVE_STATE_CLOSURE_PASS states=27 edges=" + edges
                + " denied=" + denied + " histories=2");
    }
}
