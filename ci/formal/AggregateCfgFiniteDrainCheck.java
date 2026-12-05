package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

public final class AggregateCfgFiniteDrainCheck {
    static void require(boolean b) { if (!b) throw new AssertionError(); }
    static Node node(Op op, int owner, Exit exit, Integer... edges) {
        return new Node(op, owner, -1, exit, List.of(edges));
    }
    static boolean denied(List<Boolean> flags, List<Node> nodes, int budget) {
        try { AggregateCfgFiniteDrain.verify(flags, nodes, true, budget); return false; }
        catch (IllegalArgumentException e) { return true; }
    }
    static int walk(List<Node> g, int at, boolean[] active, boolean[] seen) {
        if (active[at]) return -1;
        active[at] = true; seen[at] = true;
        int peak = 1;
        for (int target : g.get(at).successors()) {
            int child = walk(g, target, active, seen);
            if (child < 0) { active[at] = false; return -1; }
            peak = Math.max(peak, 1 + child);
        }
        active[at] = false; return peak;
    }
    public static void main(String[] args) {
        int accepted = 0, rejected = 0, shortBudget = 0;
        for (int mask = 0; mask < 512; mask++) {
            var graph = new ArrayList<Node>();
            for (int i = 0; i < 3; i++) {
                var edges = new ArrayList<Integer>();
                for (int j = 0; j < 3; j++) if ((mask & (1 << (3*i+j))) != 0) edges.add(j);
                graph.add(new Node(Op.NOP, -1, -1, edges.isEmpty() ? Exit.NORMAL : Exit.NONE, edges));
            }
            boolean[] seen = new boolean[3];
            int peak = walk(graph, 0, new boolean[3], seen);
            if (peak < 0 || !seen[0] || !seen[1] || !seen[2]) {
                require(denied(List.of(), graph, 3)); rejected++;
            } else {
                require(AggregateCfgFiniteDrain.verify(List.of(), graph, true, peak).maxEvents() == peak);
                require(denied(List.of(), graph, peak-1)); accepted++; shortBudget++;
            }
        }
        var cyclic = List.of(node(Op.NOP,-1,Exit.NONE,0,1),node(Op.NOP,-1,Exit.NORMAL));
        require(AggregateCfgLifetimeAdmission.verify(List.of(),cyclic,true).reachableStates()==2);
        require(denied(List.of(),cyclic,100));
        var valid = List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.READ,0,Exit.NONE,2),node(Op.DROP,0,Exit.NORMAL));
        require(AggregateCfgFiniteDrain.verify(List.of(false),valid,true,3).maxEvents()==3);
        require(denied(List.of(true),valid,3));
        require(denied(List.of(false),List.of(node(Op.CREATE,0,Exit.NORMAL)),1));
        require(denied(List.of(),List.of(node(Op.SUSPEND,-1,Exit.NORMAL)),1));
        require(denied(List.of(false),List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.ESCAPE,0,Exit.NORMAL)),2));
        System.out.printf("accepted=%d rejected=%d short_budget=%d directed=6%n", accepted,rejected,shortBudget);
    }
}
