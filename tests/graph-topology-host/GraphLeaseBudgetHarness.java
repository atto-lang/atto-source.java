import dev.oreslang.types.GuestClassSlots;
import java.util.Map;

/** Independent reachability oracle for the exact distinct-store slot budget. */
public final class GraphLeaseBudgetHarness {
    public static void main(String[] args) {
        int cases = 0, admitted = 0, rejected = 0, cycles = 0;
        for (int encoded = 0; encoded < 4096; encoded++) {
            var domain = new GuestClassSlots.Domain();
            var nodes = new GuestClassSlots[3];
            for (int i = 0; i < 3; i++) nodes[i] = new GuestClassSlots(domain, Map.of());
            boolean[][] reachable = new boolean[3][3];
            for (int i = 0; i < 3; i++) {
                for (int f = 0; f < 2; f++) {
                    int child = (encoded >>> (2 * (2 * i + f))) & 3;
                    nodes[i].initialize("f" + f, child == 3 ? 7 : nodes[child]);
                    if (child != 3) reachable[i][child] = true;
                }
                nodes[i].finishInitialization();
            }
            // Floyd-Warshall with no reflexive seed: root is retained only
            // when a nonempty path reaches it.
            for (int k = 0; k < 3; k++) for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
                reachable[i][j] |= reachable[i][k] && reachable[k][j];
            int protectedCount = 0, scanned = 1;
            for (int i = 0; i < 3; i++) if (reachable[0][i]) {
                protectedCount++;
                if (i != 0) scanned++;
            }
            if (reachable[0][0]) cycles++;
            for (int maxNodes = 0; maxNodes <= 3; maxNodes++) for (int maxEdges = 0; maxEdges <= 6; maxEdges++) {
                boolean expected = protectedCount <= maxNodes && 2 * scanned <= maxEdges;
                GuestClassSlots.GraphLease lease = null;
                try { lease = nodes[0].retainDescendants(maxNodes, maxEdges); }
                catch (IllegalArgumentException failure) {
                    if (!failure.getMessage().startsWith("E_COPY_BUDGET")) throw failure;
                }
                if ((lease != null) != expected) throw new AssertionError("budget mismatch graph=" + encoded + " nodes=" + maxNodes + " edges=" + maxEdges + " expected=" + expected);
                if (lease != null) {
                    if (lease.protectedCount() != protectedCount) throw new AssertionError("identity census");
                    for (int i = 0; i < 3; i++) if (nodes[i].isReadOnly() != reachable[0][i]) throw new AssertionError("wrong protected identity");
                    lease.close();
                    admitted++;
                } else rejected++;
                for (var node : nodes) if (node.isReadOnly()) throw new AssertionError("partial retention or incomplete release");
                cases++;
            }
        }
        if (cases != 114688 || admitted == 0 || rejected == 0 || cycles == 0) throw new AssertionError("coverage");
        System.out.printf("GRAPH_LEASE_BUDGET_PASS cases=%d admitted=%d rejected=%d cyclic_root_graphs=%d%n", cases, admitted, rejected, cycles);
    }
}
