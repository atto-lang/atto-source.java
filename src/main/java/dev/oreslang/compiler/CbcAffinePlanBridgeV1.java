package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;

/** Mandatory second validator for the restricted checked affine-drop plan only.
 * The original verifier still checks element types, identity, LIFO and returns.
 * This projection checks slot occupancy, disposition and normal-only exit channels, not physical allocation. */
final class CbcAffinePlanBridgeV1 {
    private static final int MAX_NODES=4097;
    private CbcAffinePlanBridgeV1() {}
    private record Pending(String id, AffineDropPlanV1.Instruction instruction) {}
    private static String slot(int id) { return "slot:"+id; }
    private static Instruction op(Op op,int id) { return new Instruction(op,slot(id)); }
    static Verified validate(AffineDropPlanV1.Plan plan) {
        AffineDropPlanVerifierV1.verify(plan);
        var symbols=new TreeSet<Integer>();
        var initial=new ArrayList<Instruction>();
        for(var owner:plan.owners()) { symbols.add(owner.slot()); initial.add(op(Op.ACQUIRE,owner.slot())); }
        var blocks=new ArrayList<Block>();
        blocks.add(new Block("entry",initial,List.of("n1")));
        var todo=new ArrayDeque<Pending>();
        todo.add(new Pending("n1",plan.entry()));
        int next=2;
        while(!todo.isEmpty()) {
            if(blocks.size()>=MAX_NODES)throw new IllegalArgumentException("E_CBC_AFFINE_BRIDGE: node budget");
            var p=todo.removeFirst();
            var ins=p.instruction();
            var ops=new ArrayList<Instruction>();
            var edges=new ArrayList<String>();
            if(ins instanceof AffineDropPlanV1.Transfer t) {
                symbols.add(t.from()); ops.add(op(Op.CONSUME,t.from()));
                if(t.to()!=AffineDropPlanV1.RETURN_SLOT) { symbols.add(t.to()); ops.add(op(Op.ACQUIRE,t.to())); }
                String id="n"+next++; edges.add(id); todo.add(new Pending(id,t.next()));
            } else if(ins instanceof AffineDropPlanV1.Drop d) {
                symbols.add(d.slot()); ops.add(op(Op.CONSUME,d.slot()));
                String id="n"+next++; edges.add(id); todo.add(new Pending(id,d.next()));
            } else if(ins instanceof AffineDropPlanV1.Branch b) {
                String yes="n"+next++, no="n"+next++;
                edges.add(yes); edges.add(no);
                todo.add(new Pending(yes,b.whenTrue())); todo.add(new Pending(no,b.whenFalse()));
            } else if(!(ins instanceof AffineDropPlanV1.Finish)) {
                throw new IllegalArgumentException("E_CBC_AFFINE_BRIDGE: unknown instruction");
            }
            blocks.add(new Block(p.id(),ops,edges));
        }
        return CbcNormalCfgV1.validate(symbols.stream().map(n->new Symbol(slot(n),Type.RESOURCE)).toList(),blocks,"entry");
    }
}
