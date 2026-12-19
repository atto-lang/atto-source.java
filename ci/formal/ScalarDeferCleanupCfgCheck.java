package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

public final class ScalarDeferCleanupCfgCheck {
    static void require(boolean b) { if (!b) throw new AssertionError(); }
    static void deny(int count, int budget) {
        try { ScalarDeferCleanupCfg.build(count, budget); }
        catch (IllegalArgumentException e) { return; }
        throw new AssertionError("accepted invalid input");
    }
    public static void main(String[] args) {
        int histories = 0, events = 0;
        for (int count = 1; count <= MAX_OWNERS; count++) {
            var cfg = ScalarDeferCleanupCfg.build(count, 3 * count + 1);
            require(cfg.progress().maxEvents() == 3 * count + 1);
            require(cfg.progress().lifetime().storage().equals(java.util.Collections.nCopies(count, Storage.STACK)));
            deny(count, 3 * count);
            List<Node> nodes = cfg.nodes();
            for (int faults = 0; faults < (1 << count); faults++) {
                int at = 0;
                boolean failed = false;
                for (int i = 0; i < count; i++) {
                    Node n = nodes.get(at); require(n.op() == Op.CREATE && n.owner() == i);
                    require(n.successors().size() == 1); at = n.successors().getFirst(); events++;
                }
                for (int i = count - 1; i >= 0; i--) {
                    Node read = nodes.get(at); require(read.op() == Op.READ && read.owner() == i);
                    require(read.successors().size() == (failed ? 1 : 2));
                    boolean fault = (faults & (1 << i)) != 0;
                    at = read.successors().get(!failed && fault ? 1 : 0); failed |= fault;
                    Node drop = nodes.get(at); require(drop.op() == Op.DROP && drop.owner() == i);
                    require(drop.successors().size() == 1); at = drop.successors().getFirst(); events += 2;
                }
                Node end = nodes.get(at); require(end.op() == Op.NOP && end.successors().isEmpty());
                require(end.exit() == (faults == 0 ? Exit.NORMAL : Exit.EXCEPTIONAL)); events++; histories++;
            }
        }
        deny(0, 100); deny(MAX_OWNERS + 1, 100);
        System.out.printf("histories=%d events=%d short_budget=8 invalid_count=2%n", histories, events);
    }
}
