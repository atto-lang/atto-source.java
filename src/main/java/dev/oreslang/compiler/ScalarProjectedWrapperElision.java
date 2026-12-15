package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import static dev.oreslang.compiler.LinkedScalarMir.*;

/** Closed scalar AOT only. Retarget one call over already evaluated MIR slots.
 * No frame observation, foreign interposition, or default compilation changes.
 */
final class ScalarProjectedWrapperElision {
    private ScalarProjectedWrapperElision() {}
    private record Plan(int target,List<Integer> slots) {}
    record Result(Map<Integer,Body> bodies,int rewritten) {}
    private static List<Instruction> rewrite(List<Instruction> input,Map<Integer,Plan> plans,int[] count) {
        var result=new ArrayList<Instruction>(input.size());
        for(var ins:input) {
            if(ins instanceof Call c && plans.containsKey(c.target())) {
                Plan p=plans.get(c.target());
                result.add(new Call(p.target(),ScalarWrapperSlots.project(c.arguments(),p.slots())));
                count[0]++;
            } else result.add(ins);
        }
        return List.copyOf(result);
    }
    private static Region rewriteRegion(Region r,Map<Integer,Plan> plans,int[] count) {
        return new Region(rewrite(r.instructions(),plans,count),r.result());
    }
    static Result elide(Map<Integer,Body> input,int entry,int arity,Set<Integer> privateSingleReturn) {
        var bodies=Map.copyOf(input);
        var before=verify(bodies,entry,arity);
        var plans=new TreeMap<Integer,Plan>();
        for(int id:privateSingleReturn) {
            Body b=bodies.get(id);
            if(id==entry || b==null || b.branch()!=null || b.instructions().size()!=1 ||
                    !(b.result() instanceof Temporary t) || t.index()!=0 ||
                    !(b.instructions().getFirst() instanceof Call call)) continue;
            Body target=bodies.get(call.target());
            if(call.target()==entry || target.branch()!=null ||
                    target.instructions().stream().anyMatch(i->i instanceof Call)) continue;
            var slots=new ArrayList<Integer>();
            boolean pure=true;
            for(Value value:call.arguments()) {
                if(value instanceof Parameter p) slots.add(p.index());
                else {pure=false;break;}
            }
            if(pure) plans.put(id,new Plan(call.target(),List.copyOf(slots)));
        }
        var next=new TreeMap<Integer,Body>();
        int[] count={0};
        for(var e:bodies.entrySet()) {
            Body b=e.getValue();
            var prefix=rewrite(b.instructions(),plans,count);
            Branch branch=b.branch();
            if(branch!=null) branch=new Branch(branch.compare(),branch.left(),branch.right(),
                    rewriteRegion(branch.yes(),plans,count),rewriteRegion(branch.no(),plans,count));
            next.put(e.getKey(),new Body(b.arity(),prefix,b.result(),branch));
        }
        var after=verify(next,entry,arity);
        if(after.work()>before.work() || after.depth()>before.depth())
            throw new IllegalArgumentException("wrapper rewrite increased admitted cost");
        return new Result(Map.copyOf(next),count[0]);
    }
}
