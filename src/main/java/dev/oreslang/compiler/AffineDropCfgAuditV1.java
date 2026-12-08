package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/**
 * Restricted bridge from the checked affine instruction plan to lifetime CFG.
 * Each initial parameter is a logical ownership token, not a new allocation.
 * Local transfers preserve token identity; return publication removes the
 * token from this invocation. The placement ranks are intentionally discarded:
 * a caller-owned parameter or result is not necessarily actor-heap storage.
 * No claims about exceptional edges, loops, loans, native code or runtime
 * completeness. Reuses the original structural verifier (including LIFO).
 */
public final class AffineDropCfgAuditV1 {
    private AffineDropCfgAuditV1() { }

    public record Report(int owners, int nodes, int reachableStates) { }

    static Report audit(AffineDropPlanV1.Plan plan) {
        AffineDropPlanVerifierV1.verify(plan);
        if (plan.owners().size() > MAX_OWNERS) throw denied("owner budget");
        var builder = new Builder();
        Map<Integer, Integer> roots = new HashMap<>();
        for (var parameter : plan.owners()) {
            roots.put(parameter.slot(), roots.size());
        }
        int ownerCount = roots.size();
        // Keep a single entry and explicit creation events for each token.
        // Construct the root chain before unfolding the plan's branch tree.
        for (int i = 0; i < ownerCount; i++) {
            int node = builder.reserve();
            builder.put(node, Op.CREATE, i, Exit.NONE, List.of(node + 1));
        }
        int entry = builder.emit(plan.entry(), roots);
        if (entry != ownerCount) throw denied("entry identity");
        var checked = AggregateCfgLifetimeAdmission.verify(
                Collections.nCopies(ownerCount, false), builder.nodes, true);
        return new Report(ownerCount, builder.nodes.size(), checked.reachableStates());
    }

    private static final class Builder {
        final ArrayList<Node> nodes = new ArrayList<>();

        int reserve() {
            if (nodes.size() >= MAX_NODES) throw denied("node budget");
            int index = nodes.size();
            nodes.add(null);
            return index;
        }

        void put(int index, Op op, int owner, Exit exit, List<Integer> edges) {
            nodes.set(index, new Node(op, owner, -1, exit, edges));
        }

        int consume(Map<Integer, Integer> roots, int slot) {
            Integer token = roots.remove(slot);
            if (token == null) throw denied("missing live token");
            return token;
        }

        int emit(AffineDropPlanV1.Instruction instruction, Map<Integer, Integer> roots) {
            int index = reserve();
            if (instruction instanceof AffineDropPlanV1.Transfer transfer) {
                int token = consume(roots, transfer.from());
                if (transfer.to() == AffineDropPlanV1.RETURN_SLOT) {
                    // ESCAPE is only an abstract boundary event here. Never
                    // export its storage rank as a caller result ABI decision.
                    put(index, Op.ESCAPE, token, Exit.NONE,
                            List.of(emit(transfer.next(), roots)));
                } else {
                    if (roots.putIfAbsent(transfer.to(), token) != null)
                        throw denied("overwritten token");
                    put(index, Op.READ, token, Exit.NONE,
                            List.of(emit(transfer.next(), roots)));
                }
            } else if (instruction instanceof AffineDropPlanV1.Drop drop) {
                int token = consume(roots, drop.slot());
                put(index, Op.DROP, token, Exit.NONE,
                        List.of(emit(drop.next(), roots)));
            } else if (instruction instanceof AffineDropPlanV1.Branch branch) {
                int yes = emit(branch.whenTrue(), new HashMap<>(roots));
                int no = emit(branch.whenFalse(), new HashMap<>(roots));
                put(index, Op.NOP, -1, Exit.NONE, List.of(yes, no));
            } else if (instruction instanceof AffineDropPlanV1.Finish) {
                if (!roots.isEmpty()) throw denied("live token at finish");
                put(index, Op.NOP, -1, Exit.NORMAL, List.of());
            } else {
                throw denied("unmodeled instruction");
            }
            return index;
        }
    }

    private static IllegalArgumentException denied(String reason) {
        return new IllegalArgumentException("E_AFFINE_DROP_CFG_AUDIT_V1: " + reason);
    }
}
