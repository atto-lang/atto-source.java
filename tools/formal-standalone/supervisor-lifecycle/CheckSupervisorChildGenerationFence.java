import dev.oreslang.runtime.SupervisorChildGenerationFence;
import java.util.HashMap;
import java.util.Map;

/** Executable bounded oracle for the production child-incarnation fence. */
public final class CheckSupervisorChildGenerationFence {
    private CheckSupervisorChildGenerationFence() {}

    public static void main(String[] args) {
        long[] epochs = {Long.MIN_VALUE, -1, 0, 1, 2, 3, Long.MAX_VALUE};
        long[] ids = {Long.MIN_VALUE, 0, 1, 2, 3, Long.MAX_VALUE};
        long[] choices = {0, 1, 2, 3, Long.MAX_VALUE};
        long checks = 0, accepted = 0, rejected = 0;
        for (long a : choices) for (long b : choices) for (long c : choices) {
            Map<Long, Long> initial = new HashMap<>();
            if (a != 0) initial.put(1L, a);
            if (b != 0) initial.put(2L, b);
            if (c != 0) initial.put(Long.MAX_VALUE, c);
            var fence = new SupervisorChildGenerationFence(initial);
            initial.clear(); // Later caller changes cannot change frozen authority.
            for (long id : ids) for (long claimed : epochs) for (long observed : epochs) {
                long pinned = id == 1 ? a : id == 2 ? b : id == Long.MAX_VALUE ? c : 0;
                boolean expected = pinned != 0 && pinned == claimed && pinned == observed;
                boolean actual;
                try {
                    fence.requireReceipt(id, claimed, observed);
                    actual = true;
                } catch (IllegalStateException e) {
                    actual = false;
                }
                if (actual != expected) throw new AssertionError("receipt mismatch: " + id + "/" + claimed + "/" + observed);
                checks++;
                if (actual) accepted++; else rejected++;
            }
            try {
                fence.expectedEpochs().put(99L, 1L);
                throw new AssertionError("mutable snapshot");
            } catch (UnsupportedOperationException expected) {
                checks++;
            }
        }
        for (Map<Long, Long> invalid : java.util.List.of(Map.of(0L, 1L), Map.of(-1L, 1L), Map.of(1L, 0L), Map.of(1L, -1L))) {
            try {
                new SupervisorChildGenerationFence(invalid);
                throw new AssertionError("invalid snapshot accepted");
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        }
        if (accepted == 0 || rejected == 0) throw new AssertionError("vacuous coverage");
        System.out.printf("PASS: %d assertions; %d accepted receipts; %d rejected receipts%n", checks, accepted, rejected);
    }
}
