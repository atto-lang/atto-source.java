package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockStackPlanHarness {
    static Value ref(int i){return new Ref(i);}
    static Value lit(){return new Literal(17);}
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    static void read(Value v,int[] storage,List<Integer> slots) {
        if(v instanceof Ref r)check(storage[slots.get(r.index())]==r.index(),"live value overwritten");
    }
    static void checkBlock(Block b,ScalarBlockStackPlan.BlockPlan p){
        int[] storage=new int[p.cells()];Arrays.fill(storage,-1);
        for(int i=0;i<b.arity();i++)storage[p.valueSlots().get(i)]=i;
        for(int i=0;i<b.instructions().size();i++){
            var a=b.instructions().get(i);read(a.left(),storage,p.valueSlots());read(a.right(),storage,p.valueSlots());
            int v=b.arity()+i;storage[p.valueSlots().get(v)]=v;
        }
        switch(b.terminal()){
            case Return r -> read(r.value(),storage,p.valueSlots());
            case Jump j -> {for(Value v:j.edge().arguments())read(v,storage,p.valueSlots());}
            case Branch br -> {
                read(br.left(),storage,p.valueSlots());read(br.right(),storage,p.valueSlots());
                for(Value v:br.yes().arguments())read(v,storage,p.valueSlots());
                for(Value v:br.no().arguments())read(v,storage,p.valueSlots());
            }
        }
    }
    static void enumerate(int arity,int count,ArrayList<Arithmetic> ops,int[] tally){
        int n=arity+ops.size();
        if(ops.size()==count){
            for(int ret=-1;ret<n;ret++){
                var b=new Block(arity,ops,new Return(ret<0?lit():ref(ret)));
                var p=ScalarBlockStackPlan.plan(List.of(b),arity);
                checkBlock(b,p.blocks().getFirst());check(p.edgeScratchCells()==0,"scratch");
                check(p.payloadCells()<=n,"inventory");tally[0]++;
                if(p.payloadCells()<n)tally[1]++;
            }
            return;
        }
        for(int a=-1;a<n;a++)for(int b=-1;b<n;b++){
            ops.add(new Arithmetic(Op.ADD,a<0?lit():ref(a),b<0?lit():ref(b)));
            enumerate(arity,count,ops,tally);ops.removeLast();
        }
    }
    public static void main(String[] args){
        int[] tally={0,0};
        for(int arity=0;arity<=3;arity++)for(int n=0;n<=3;n++)enumerate(arity,n,new ArrayList<>(),tally);
        var b0=new Block(2,List.of(new Arithmetic(Op.ADD,ref(0),ref(1))),
                new Branch(Compare.EQ,ref(0),ref(1),new Edge(1,List.of(ref(1),ref(0))),new Edge(1,List.of(ref(2),ref(1)))));
        var b1=new Block(2,List.of(new Arithmetic(Op.SUB,ref(0),ref(1))),new Return(ref(2)));
        var p=ScalarBlockStackPlan.plan(List.of(b0,b1),2);
        checkBlock(b0,p.blocks().get(0));checkBlock(b1,p.blocks().get(1));
        check(p.payloadCells()==3&&p.edgeScratchCells()==2&&p.totalCellBytes()==40,"branch cells");
        var chain=new ArrayList<Arithmetic>();
        for(int i=0;i<255;i++)chain.add(new Arithmetic(Op.ADD,ref(i),lit()));
        var longPlan=ScalarBlockStackPlan.plan(List.of(new Block(1,chain,new Return(ref(255)))),1);
        check(longPlan.payloadCells()==1,"chain reuse");
        try{ScalarBlockStackPlan.plan(List.of(new Block(1,List.of(),new Return(ref(1)))),1);throw new AssertionError("invalid accepted");}
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("undefined"),"wrong reject");}
        System.out.printf("SCALAR_BLOCK_STACK_PLAN_PASS cases=%d reused=%d branch=1 chain=255 negative=1%n",tally[0],tally[1]);
    }
}
