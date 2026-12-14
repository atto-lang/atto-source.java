package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.oreslang.compiler.LinkedScalarMir.*;

/**
 * Verified, bounded expansion of nonrecursive straight-line calls into the
 * selected function. Entry terminal branches stay lazy. No native CALL frame
 * or physical stack guarantee; this is a restricted inlining profile.
 */
final class ScalarLinkedStackInline {
    private ScalarLinkedStackInline() {}
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_SCALAR_LINKED_STACK_INLINE_V1: "+reason);
    }
    private static final class Budget {
        int work, arithmetic;
        void step(){if(++work>MAX_WORK)throw deny("expanded work budget");}
        void operation(){if(++arithmetic>256)throw deny("expanded arithmetic budget");}
    }
    private static Value map(Value v,List<Value> params,List<Value> temps) {
        return switch(v) {
            case Constant c -> c;
            case Parameter p -> params.get(p.index());
            case Temporary t -> temps.get(t.index());
        };
    }
    private static void region(List<Instruction> input,List<Value> params,List<Value> temps,
                               ArrayList<Instruction> output,Map<Integer,Body> bodies,Budget budget,int depth) {
        if(depth>MAX_DEPTH)throw deny("inline depth");
        for(Instruction instruction:input) {
            budget.step();
            Value result;
            if(instruction instanceof Arithmetic a) {
                budget.operation();
                result=new Temporary(output.size());
                output.add(new Arithmetic(a.op(),map(a.left(),params,temps),map(a.right(),params,temps)));
            } else if(instruction instanceof Call call) {
                Body target=bodies.get(call.target());
                if(target.branch()!=null)throw deny("branching callee unsupported");
                var args=new ArrayList<Value>();
                for(Value arg:call.arguments())args.add(map(arg,params,temps));
                var local=new ArrayList<Value>();
                region(target.instructions(),args,local,output,bodies,budget,depth+1);
                result=map(target.result(),args,local);
            } else throw deny("unsupported instruction");
            temps.add(result);
        }
    }
    private static Region arm(Region r,List<Value> params,List<Value> prefixTemps,
                              ArrayList<Instruction> prefix,Map<Integer,Body> bodies,Budget budget) {
        var output=new ArrayList<>(prefix);
        var temps=new ArrayList<>(prefixTemps);
        region(r.instructions(),params,temps,output,bodies,budget,1);
        return new Region(output.subList(prefix.size(),output.size()),map(r.result(),params,temps));
    }
    static Body expand(Map<Integer,Body> input,int entry,int arity) {
        var bodies=Map.copyOf(input);
        verify(bodies,entry,arity);
        Body body=bodies.get(entry);
        var params=new ArrayList<Value>();
        for(int i=0;i<arity;i++)params.add(new Parameter(i));
        var output=new ArrayList<Instruction>();
        var temps=new ArrayList<Value>();
        var budget=new Budget();
        region(body.instructions(),params,temps,output,bodies,budget,1);
        Body result;
        if(body.branch()==null)result=new Body(arity,output,map(body.result(),params,temps));
        else {
            Branch b=body.branch();
            Region yes=arm(b.yes(),params,temps,output,bodies,budget);
            Region no=arm(b.no(),params,temps,output,bodies,budget);
            result=new Body(arity,output,null,new Branch(b.compare(),map(b.left(),params,temps),
                    map(b.right(),params,temps),yes,no));
        }
        verify(Map.of(0,result),0,arity);
        return result;
    }
}
