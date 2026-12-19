package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Emit actual verified C for a bounded stack-usage report; no ABI guarantee. */
final class ScalarStackUsageProbe {
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]);
        var chain=new ArrayList<Arithmetic>();
        for(int i=0;i<255;i++)chain.add(new Arithmetic(Op.ADD,new Ref(i),new Literal(1)));
        var blocks=List.of(new Block(1,chain,new Return(new Ref(255))));
        var plan=ScalarBlockStackPlan.plan(blocks,1);
        if(plan.totalCellBytes()!=8)throw new AssertionError("unexpected payload");
        Files.writeString(dir.resolve("chain.c"),ScalarBlockStackC.emit(blocks,1));
        var b0=new Block(2,List.of(new Arithmetic(Op.ADD,new Ref(0),new Ref(1))),
                new Branch(Compare.EQ,new Ref(0),new Ref(1),new Edge(1,List.of(new Ref(1),new Ref(0))),new Edge(1,List.of(new Ref(2),new Ref(1)))));
        var b1=new Block(2,List.of(new Arithmetic(Op.SUB,new Ref(0),new Ref(1))),new Return(new Ref(2)));
        var branch=List.of(b0,b1);
        if(ScalarBlockStackPlan.plan(branch,2).totalCellBytes()!=40)throw new AssertionError("branch payload");
        Files.writeString(dir.resolve("branch.c"),ScalarBlockStackC.emit(branch,2));
        System.out.println("SCALAR_STACK_USAGE_SOURCES chain_logical=8 branch_logical=40");
    }
}
