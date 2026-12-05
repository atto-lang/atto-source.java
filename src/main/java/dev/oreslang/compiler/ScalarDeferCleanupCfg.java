package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/** Complete explicit scalar-defer event inventory; costs are CFG events, not machine work. */
final class ScalarDeferCleanupCfg {
    private ScalarDeferCleanupCfg() {}
    record Verified(List<Node> nodes, AggregateCfgFiniteDrain.Result progress) {
        Verified { nodes = List.copyOf(nodes); }
    }
    static Verified build(int count, int eventBudget) {
        if (count < 1 || count > MAX_OWNERS) throw deny("capture count");
        var builder = new Builder(count);
        int cleanup = builder.cleanup(count - 1, false);
        for (int i = 0; i < count; i++) {
            builder.nodes.set(i, node(Op.CREATE, i, Exit.NONE,
                    i + 1 == count ? cleanup : i + 1));
        }
        var nodes = List.copyOf(builder.nodes);
        var progress = AggregateCfgFiniteDrain.verify(java.util.Collections.nCopies(count, false),
                nodes, true, eventBudget);
        return new Verified(nodes, progress);
    }
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_SCALAR_DEFER_CFG: " + why);
    }
    private static Node node(Op op, int owner, Exit exit, Integer... successors) {
        return new Node(op, owner, -1, exit, List.of(successors));
    }
    private static final class Builder {
        final ArrayList<Node> nodes = new ArrayList<>();
        final int[][] entries;
        Builder(int count) {
            for (int i = 0; i < count; i++) nodes.add(null);
            entries = new int[count + 1][2];
            for (int[] row : entries) Arrays.fill(row, -1);
        }
        int add(Node n) {
            if (nodes.size() >= MAX_NODES) throw deny("CFG budget");
            nodes.add(n);
            return nodes.size() - 1;
        }
        int cleanup(int owner, boolean failed) {
            int bit = failed ? 1 : 0;
            int cached = entries[owner + 1][bit];
            if (cached >= 0) return cached;
            if (owner < 0) {
                int end = add(node(Op.NOP, -1, failed ? Exit.EXCEPTIONAL : Exit.NORMAL));
                entries[0][bit] = end;
                return end;
            }
            int ok = add(node(Op.DROP, owner, Exit.NONE, cleanup(owner - 1, failed)));
            // Once a pending error exists, success and failure have identical
            // abstract lifetime/exit state. Merge those two outcomes here.
            int id = failed
                    ? add(node(Op.READ, owner, Exit.NONE, ok))
                    : add(node(Op.READ, owner, Exit.NONE, ok,
                        add(node(Op.DROP, owner, Exit.NONE, cleanup(owner - 1, true)))));
            entries[owner + 1][bit] = id;
            return id;
        }
    }
}
