import dev.oreslang.compiler.GpuLaunchFootprints;
import dev.oreslang.compiler.GpuLaunchFootprints.Access;
import dev.oreslang.compiler.GpuLaunchFootprints.Limits;
import dev.oreslang.compiler.GpuLaunchFootprints.QueueScope;
import dev.oreslang.compiler.GpuLaunchFootprints.View;
import java.util.ArrayList;
import java.util.List;

/** Independent per-byte oracle for the existing host-only footprint verifier. */
public final class GpuLaunchFootprintsExhaustiveOracle {
    private static final QueueScope SCOPE = new QueueScope("tenant", "gpu", "queue", 1);
    private static final Limits LIMITS = new Limits(3, 15);
    private static long checks;
    private static long accepted;
    private static long rejected;

    private static boolean oracle(List<View> views) {
        // This deliberately does not sort or use the implementation's max-end algorithm.
        for (int cell = 0; cell < 5; cell++) {
            int readers = 0;
            int writers = 0;
            for (View view : views) {
                if (cell >= view.byteOffset() && cell < view.byteOffset() + view.byteLength()) {
                    if (view.access() == Access.READ) readers++;
                    else writers++;
                }
            }
            if (writers > 1 || (writers == 1 && readers > 0)) return false;
        }
        return true;
    }

    private static void verify(List<View> views) {
        boolean actual;
        try {
            GpuLaunchFootprints.validate(SCOPE, views, LIMITS);
            actual = true;
        } catch (IllegalArgumentException failure) {
            if (!failure.getMessage().startsWith("GPU-LAUNCH-005: overlapping")) throw failure;
            actual = false;
        }
        if (actual != oracle(views)) throw new AssertionError("oracle mismatch: " + views);
        checks++;
        if (actual) accepted++;
        else rejected++;
    }

    public static void main(String[] args) {
        List<View> domain = new ArrayList<>();
        for (int start = 0; start < 5; start++) {
            for (int end = start + 1; end <= 5; end++) {
                for (Access access : Access.values()) {
                    domain.add(new View("tenant", "gpu", "allocation", 1, 5,
                            start, end - start, 1, access));
                }
            }
        }
        for (View a : domain) {
            for (View b : domain) {
                verify(List.of(a, b));
                for (View c : domain) verify(List.of(a, b, c));
            }
        }
        if (checks != 93150 || accepted == 0 || rejected == 0) throw new AssertionError("vacuous coverage");
        System.out.printf("HOST_ONLY checks=%d accepted=%d rejected=%d gpu_executed=false%n",
                checks, accepted, rejected);
    }
}
