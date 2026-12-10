package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;

/** Standalone dependency-free regression probe; also invoked by JUnit. */
final class CbcOwnershipMirBudgetProbe {
    private static void check(boolean condition){if(!condition)throw new AssertionError("budget probe");}
    private static void reject(Runnable r){try{r.run();}catch(IllegalArgumentException expected){return;}throw new AssertionError("invalid input admitted");}
    private static List<Symbol> symbols(int n){var out=new ArrayList<Symbol>();for(int i=0;i<n;i++)out.add(new Symbol("r"+i,Type.RESOURCE));return out;}
    private static Instruction op(Op op,int i){return new Instruction(op,"r"+i);}
    private static List<Block> chain(int n){var out=new ArrayList<Block>();for(int i=0;i<n;i++)out.add(new Block("b"+i,List.of(),i+1<n?List.of("b"+(i+1)):List.of()));return out;}
    public static void main(String[] args){
        var syms=symbols(MAX_SYMBOLS);
        var acquire=new ArrayList<Instruction>();var consume=new ArrayList<Instruction>();
        for(int i=0;i<MAX_SYMBOLS;i++){acquire.add(op(Op.ACQUIRE,i));consume.add(op(Op.CONSUME,i));}
        var blocks=List.of(new Block("a",acquire,List.of("b","c")),new Block("b",List.of(op(Op.USE,255)),List.of("d")),new Block("c",List.of(),List.of("d")),new Block("d",consume,List.of()));
        check(validate(syms,blocks,"a").symbols().size()==MAX_SYMBOLS);
        reject(()->validate(symbols(MAX_SYMBOLS+1),blocks,"a"));
        check(validate(List.of(),chain(MAX_BLOCKS),"b0").blocks().size()==MAX_BLOCKS);
        reject(()->validate(List.of(),chain(MAX_BLOCKS+1),"b0"));
        var many=new ArrayList<Instruction>();for(int i=0;i<MAX_OPS/2;i++){many.add(op(Op.ACQUIRE,0));many.add(op(Op.CONSUME,0));}
        check(validate(syms,List.of(new Block("a",many,List.of())),"a").blocks().size()==1);
        reject(()->validate(syms,List.of(new Block("a",many,List.of("b")),new Block("b",List.of(op(Op.ACQUIRE,0)),List.of())),"a"));
        var oversized=new ArrayList<>(many);oversized.add(op(Op.ACQUIRE,0));reject(()->new Block("a",oversized,List.of()));
        var dense=new ArrayList<Block>();var ids=new ArrayList<String>();for(int i=0;i<256;i++)ids.add("b"+i);
        for(int i=0;i<256;i++){var successors=new ArrayList<String>();for(int j=1;j<=128;j++)successors.add(ids.get((i+j)%256));dense.add(new Block(ids.get(i),List.of(),successors));}
        check(validate(List.of(),dense,"b0").blocks().size()==256); // no liveness claim
        dense.set(0,new Block("b0",List.of(),ids.subList(0,129)));reject(()->validate(List.of(),dense,"b0"));
        reject(()->new Symbol("x".repeat(MAX_ID+1),Type.RESOURCE));
        reject(()->new Block("a",List.of(),List.of("x".repeat(MAX_ID+1))));
        reject(()->validate(syms,List.of(new Block("a",acquire,List.of("b","c")),new Block("b",consume,List.of("d")),new Block("c",List.of(),List.of("d")),new Block("d",List.of(),List.of())),"a"));
        System.out.println("CBC_MIR_BUDGET_PASS 4 positive / 8 negative controls");
    }
}
