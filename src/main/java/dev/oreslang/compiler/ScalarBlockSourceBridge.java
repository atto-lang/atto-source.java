package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Restricted bridge from checked call-free linked scalar MIR to block MIR. */
final class ScalarBlockSourceBridge {
    private ScalarBlockSourceBridge() {}
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_SCALAR_BLOCK_SOURCE_V1: "+reason);
    }
    private static int index(LinkedScalarMir.Value v,int arity) {
        return switch(v) {
            case LinkedScalarMir.Parameter p -> p.index();
            case LinkedScalarMir.Temporary t -> arity+t.index();
            case LinkedScalarMir.Constant ignored -> -1;
        };
    }
    private static Value map(LinkedScalarMir.Value v,int arity,Map<Integer,Integer> ids) {
        if(v instanceof LinkedScalarMir.Constant c)return new Literal(c.value());
        Integer id=ids.get(index(v,arity));
        if(id==null)throw deny("unmapped value");
        return new Ref(id);
    }
    private static Arithmetic instruction(LinkedScalarMir.Instruction ins,int arity,Map<Integer,Integer> ids) {
        if(!(ins instanceof LinkedScalarMir.Arithmetic a))throw deny("calls unsupported");
        return new Arithmetic(Op.valueOf(a.op().name()),map(a.left(),arity,ids),map(a.right(),arity,ids));
    }
    private static void capture(LinkedScalarMir.Value v,int arity,int prefix,TreeSet<Integer> captures) {
        int id=index(v,arity);
        if(id>=0&&id<prefix)captures.add(id);
    }
    private record Arm(Block block,Edge edge){}
    private static Arm arm(LinkedScalarMir.Region r,int arity,int prefix,int target) {
        var captures=new TreeSet<Integer>();
        for(var ins:r.instructions()){
            if(!(ins instanceof LinkedScalarMir.Arithmetic a))throw deny("calls unsupported");
            capture(a.left(),arity,prefix,captures);capture(a.right(),arity,prefix,captures);
        }
        capture(r.result(),arity,prefix,captures);
        if(captures.size()>8)throw deny("edge capture budget");
        var args=new ArrayList<Value>();var ids=new HashMap<Integer,Integer>();
        for(int id:captures){ids.put(id,args.size());args.add(new Ref(id));}
        var ops=new ArrayList<Arithmetic>();
        for(var ins:r.instructions()){
            ops.add(instruction(ins,arity,ids));
            ids.put(prefix+ops.size()-1,captures.size()+ops.size()-1);
        }
        return new Arm(new Block(captures.size(),ops,new Return(map(r.result(),arity,ids))),new Edge(target,args));
    }
    static String emit(LinkedScalarMir.Body body) {
        // The caller verifies the full source-derived linked MIR. Verify again
        // at this restricted boundary; never allow an unverified bridge input.
        LinkedScalarMir.verify(Map.of(0,body),0,body.arity());
        int arity=body.arity();
        var ids=new HashMap<Integer,Integer>();
        for(int i=0;i<arity;i++)ids.put(i,i);
        var ops=new ArrayList<Arithmetic>();
        for(var ins:body.instructions()){
            ops.add(instruction(ins,arity,ids));
            int id=arity+ops.size()-1;ids.put(id,id);
        }
        if(body.branch()==null)
            return ScalarBlockStackC.emit(List.of(new Block(arity,ops,new Return(map(body.result(),arity,ids)))),arity);
        var br=body.branch();int prefix=arity+ops.size();
        var yes=arm(br.yes(),arity,prefix,1);var no=arm(br.no(),arity,prefix,2);
        var entry=new Block(arity,ops,new Branch(Compare.valueOf(br.compare().name()),
                map(br.left(),arity,ids),map(br.right(),arity,ids),yes.edge(),no.edge()));
        return ScalarBlockStackC.emit(List.of(entry,yes.block(),no.block()),arity);
    }
}
