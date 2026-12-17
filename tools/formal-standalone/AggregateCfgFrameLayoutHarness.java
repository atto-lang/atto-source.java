package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;
import static dev.oreslang.compiler.AggregateCfgFrameLayout.*;

public final class AggregateCfgFrameLayoutHarness {
    private AggregateCfgFrameLayoutHarness() {}
    private static Node n(Op op, int owner, Exit exit, Integer... successors) {
        return new Node(op, owner, -1, exit, List.of(successors));
    }
    private static Node n(Op op, int owner, int successor) {
        return n(op, owner, Exit.NONE, successor);
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void deny(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("expected rejection");
    }
    // Independently inspect actual returned extents, rather than requiring
    // first-fit offsets. The oracle uses a byte occupancy map per domain.
    private static void verifyLayout(AggregateCfgFrameLayout.Plan p, List<Capture> captures,
                                     List<Storage> expected, int sb, int cb) {
        check(p.slots().size() == expected.size(), "owner identity");
        check(p.stackBytes() <= sb && p.continuationBytes() <= cb, "budget");
        check(p.stackAlignment() > 0 && p.continuationAlignment() > 0, "alignment");
        check(p.stackBytes() % p.stackAlignment() == 0
                && p.continuationBytes() % p.continuationAlignment() == 0, "frame padding");
        boolean[] s = new boolean[p.stackBytes()], c = new boolean[p.continuationBytes()];
        int sa = 1, ca = 1;
        for (int i = 0; i < expected.size(); i++) {
            Slot slot = p.slots().get(i);
            Capture cap = captures.get(i);
            check(slot.storage() == expected.get(i), "domain");
            if (slot.storage() == Storage.UNUSED) {
                check(slot.offset() == -1 && slot.bytes() == 0, "unused");
                continue;
            }
            check(slot.bytes() == cap.bytes() && slot.alignment() == cap.alignment(), "extent");
            boolean[] occupied = slot.storage() == Storage.STACK ? s : c;
            check(slot.offset() >= 0 && slot.offset() % cap.alignment() == 0
                    && slot.offset() <= occupied.length - cap.bytes(), "bounds");
            for (int b = slot.offset(); b < slot.offset() + cap.bytes(); b++) {
                check(!occupied[b], "alias"); occupied[b] = true;
            }
            if (slot.storage() == Storage.STACK) sa = Math.max(sa, cap.alignment());
            else ca = Math.max(ca, cap.alignment());
        }
        check(p.stackAlignment() == sa && p.continuationAlignment() == ca, "domain alignment");
    }
    // Create all owners; drop mask-selected owners before suspension, then
    // drop the others. No lifetime classification is inferred from the plan.
    private static List<Node> graph(int owners, int mask) {
        var g = new ArrayList<Node>();
        for (int i = 0; i < owners; i++) g.add(n(Op.CREATE, i, g.size()+1));
        for (int i = 0; i < owners; i++) if ((mask & (1 << i)) != 0) g.add(n(Op.DROP, i, g.size()+1));
        g.add(n(Op.SUSPEND, -1, g.size()+1));
        for (int i = 0; i < owners; i++) if ((mask & (1 << i)) == 0) g.add(n(Op.DROP, i, g.size()+1));
        g.add(n(Op.NOP, -1, Exit.NORMAL));
        return g;
    }
    public static void main(String[] args) {
        int cases = 0;
        for (int owners = 1; owners <= 4; owners++) {
            int choices = 1;
            for (int i = 0; i < owners; i++) choices *= 6;
            for (int mask = 0; mask < (1 << owners); mask++) {
                for (int combination = 0; combination < choices; combination++) {
                    var caps = new ArrayList<Capture>();
                    var expected = new ArrayList<Storage>();
                    var dynamic = new ArrayList<Boolean>();
                    int code = combination;
                    for (int i = 0; i < owners; i++) {
                        int choice = code % 6; code /= 6;
                        boolean stack = (mask & (1 << i)) != 0;
                        caps.add(new Capture(1 + choice % 3, choice < 3 ? 1 : 4, !stack));
                        expected.add(stack ? Storage.STACK : Storage.CONTINUATION);
                        dynamic.add(false);
                    }
                    var cfg = graph(owners, mask);
                    var p = AggregateCfgFrameLayout.plan(caps, dynamic, cfg, true, 64, 64);
                    verifyLayout(p, caps, expected, 64, 64);
                    if (p.stackBytes() > 0)
                        deny(() -> AggregateCfgFrameLayout.plan(caps, dynamic, cfg, true, p.stackBytes()-1, 64));
                    if (p.continuationBytes() > 0)
                        deny(() -> AggregateCfgFrameLayout.plan(caps, dynamic, cfg, true, 64, p.continuationBytes()-1));
                    cases++;
                }
            }
        }
        var caps = List.of(new Capture(4,4,true), new Capture(4,4,true));
        var flags = List.of(false,false);
        var branch = List.of(n(Op.NOP,-1,Exit.NONE,1,3), n(Op.CREATE,0,2),
                n(Op.DROP,0,Exit.NORMAL), n(Op.CREATE,1,4), n(Op.DROP,1,Exit.EXCEPTIONAL));
        verifyLayout(AggregateCfgFrameLayout.plan(caps,flags,branch,true,8,0),
                caps,List.of(Storage.STACK,Storage.STACK),8,0);
        deny(() -> AggregateCfgFrameLayout.plan(caps,flags,branch,true,4,0));
        var cyclic = List.of(n(Op.CREATE,0,1),n(Op.NOP,-1,Exit.NONE,1,2),
                n(Op.DROP,0,Exit.EXCEPTIONAL));
        verifyLayout(AggregateCfgFrameLayout.plan(caps,flags,cyclic,true,4,0),
                caps,List.of(Storage.STACK,Storage.UNUSED),4,0);
        var one = List.of(new Capture(4,4,false));
        var single = List.of(false);
        deny(() -> AggregateCfgFrameLayout.plan(one,single,graph(1,0),true,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(one,List.of(true),graph(1,1),true,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(one,single,List.of(n(Op.CREATE,0,1),
                n(Op.ESCAPE,0,Exit.NORMAL)),true,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(one,single,graph(1,1),false,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(one,single,List.of(n(Op.CREATE,0,Exit.NORMAL)),true,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(List.of(new Capture(4,3,false)),single,graph(1,1),true,4,4));
        deny(() -> AggregateCfgFrameLayout.plan(caps,single,graph(1,1),true,8,4));
        deny(() -> AggregateCfgFrameLayout.plan(one,single,graph(1,1),true,4,-1));
        System.out.println("AGGREGATE_CFG_FRAME_LAYOUT_PASS cases=" + cases + " directed=11");
    }
}
