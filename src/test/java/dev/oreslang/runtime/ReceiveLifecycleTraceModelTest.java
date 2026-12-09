package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded sequential differential model, not a concurrent refinement proof. */
final class ReceiveLifecycleTraceModelTest {
    private enum Phase { RUNNING, SUSPENDED, RETIRED }
    private enum Op { SUSPEND, FINISH, COMPLETE, CANCEL }

    private static Phase next(Phase state, Op op) {
        return switch (op) {
            case SUSPEND -> state == Phase.RUNNING ? Phase.SUSPENDED : null;
            case FINISH -> state == Phase.RUNNING ? Phase.RETIRED : null;
            case COMPLETE -> state == Phase.SUSPENDED ? Phase.RETIRED : null;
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

    @Test
    void allLengthFiveTwoInvocationTracesConserveRootsAndRejectInvalidTransitions() {
        int denied = 0;
        int transitions = 0;
        final int traces = 32768; // (two targets * four operations)^5
        for (int trace = 0; trace < traces; trace++) {
            var owner = ExecutionContext.actor(99, 1, 25, 17, 1, 0, 0);
            var arena = new ActorFrameArena(owner.allocationDomain(), 2, 128);
            var invocations = new ActorReceiveInvocation[] {
                    ActorReceiveInvocation.begin(arena), ActorReceiveInvocation.begin(arena)
            };
            assertNotEquals(invocations[0].executionContext().id(), invocations[1].executionContext().id());
            var phases = new Phase[] { Phase.RUNNING, Phase.RUNNING };
            int word = trace;
            for (int step = 0; step < 5; step++, word /= 8) {
                int digit = word % 8;
                int target = digit / 4;
                Op op = Op.values()[digit % 4];
                Phase expected = next(phases[target], op);
                String label = "trace=" + trace + " step=" + step + " op=" + op + " target=" + target;
                if (expected == null) {
                    assertThrows(IllegalStateException.class, () -> apply(invocations[target], op), label);
                    denied++;
                } else {
                    apply(invocations[target], op);
                    phases[target] = expected;
                }
                int live = 0;
                for (int j = 0; j < 2; j++) {
                    assertEquals(phases[j] == Phase.SUSPENDED, invocations[j].suspended(), label);
                    assertEquals(phases[j] == Phase.RETIRED, invocations[j].retired(), label);
                    if (phases[j] != Phase.RETIRED) live++;
                }
                assertEquals(live, arena.liveFrames(), label);
                assertEquals(live * ActorReceiveInvocation.ROOT_BYTES, arena.usedBytes(), label);
                assertFalse(arena.isPoisoned(), label);
                transitions++;
            }
            for (var invocation : invocations) invocation.cancelAfterFailure();
            assertEquals(0, arena.liveFrames());
            assertEquals(0, arena.usedBytes());
            arena.retireQuiesced();
        }
        assertEquals(163840, transitions);
        assertEquals(78126, denied);
        System.out.println("RECEIVE_LIFECYCLE_TRACE_PASS traces=" + traces
                + " transitions=" + transitions + " denied=" + denied);
    }
}
