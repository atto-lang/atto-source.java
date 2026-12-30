package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/** Opt-in strict, acyclic explicit-event CFG admission; not machine instruction cost. */
final class AggregateCfgFiniteDrain {
    private AggregateCfgFiniteDrain() {}
    record Result(Plan lifetime, int maxEvents) {}
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_FINITE_DRAIN: " + why);
    }
    static Result verify(List<Boolean> dynamic, List<Node> input, boolean complete, int eventBudget) {
        if (dynamic == null || dynamic.size() > MAX_OWNERS || input == null ||
                input.isEmpty() || input.size() > MAX_NODES || eventBudget < 1 || !complete)
            throw deny("shape or budget");
        // Freeze both inventories before the two analyses consume the same graph.
        var flags = List.copyOf(dynamic);
        var nodes = new ArrayList<Node>();
        int edges = 0;
        for (Node n : List.copyOf(input)) {
            if (n.successors() == null || n.successors().size() > MAX_EDGES - edges)
                throw deny("edge budget");
            var successors = List.copyOf(n.successors());
            if (successors.size() > MAX_EDGES - edges) throw deny("edge budget");
            edges += successors.size();
            if (n.op() == Op.SUSPEND || n.op() == Op.ESCAPE) throw deny("non-strict event");
            nodes.add(new Node(n.op(), n.owner(), n.loan(), n.exit(), successors));
        }
        var frozen = List.copyOf(nodes);
        var lifetime = AggregateCfgLifetimeAdmission.verify(flags, frozen, complete);
        if (lifetime.storage().stream().anyMatch(s -> s != Storage.STACK && s != Storage.UNUSED))
            throw deny("non-stack storage");
        int count = frozen.size();
        int[] incoming = new int[count], longest = new int[count];
        for (Node n : frozen) for (int target : n.successors()) incoming[target]++;
        var queue = new ArrayDeque<Integer>();
        for (int i = 0; i < count; i++) if (incoming[i] == 0) queue.add(i);
        longest[0] = 1;
        int visited = 0, peak = 0;
        while (!queue.isEmpty()) {
            int i = queue.remove(); visited++;
            if (longest[i] == 0) throw deny("unreachable event");
            peak = Math.max(peak, longest[i]);
            for (int target : frozen.get(i).successors()) {
                longest[target] = Math.max(longest[target], longest[i] + 1);
                if (--incoming[target] == 0) queue.add(target);
            }
        }
        if (visited != count) throw deny("cyclic drain requires separate proof");
        if (peak > eventBudget) throw deny("event budget");
        return new Result(lifetime, peak);
    }
}
