package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
public final class CbcNormalCfgV1Probe {
    private static final List<Symbol> SYMBOLS=List.of(new Symbol("a",Type.RESOURCE),new Symbol("b",Type.RESOURCE),new Symbol("c",Type.RESOURCE));
    private static List<Instruction> ops(int mask,Op op){var out=new ArrayList<Instruction>();for(int i=0;i<3;i++)if((mask&(1<<i))!=0)out.add(new Instruction(op,SYMBOLS.get(i).name()));return out;}
    private static Block b(String id,List<Instruction> ops,String... next){return new Block(id,ops,List.of(next));}
    private static void need(boolean ok){if(!ok)throw new AssertionError();}
    private static boolean accepted(List<Block> blocks){
        try{var v=CbcNormalCfgV1.validate(SYMBOLS,blocks,"entry");need(v.symbols().equals(SYMBOLS)&&v.blocks().equals(blocks)&&v.entry().equals("entry"));return true;}
        catch(IllegalArgumentException e){return false;}
    }
    public static void main(String[] args){
        int cases=0,pos=0;
        for(int live=0;live<8;live++)for(int left=0;left<8;left++)for(int right=0;right<8;right++)for(int drop=0;drop<8;drop++){
            var graph=List.of(b("entry",ops(live,Op.ACQUIRE),"left","right"),b("left",ops(left,Op.CONSUME),"join"),b("right",ops(right,Op.CONSUME),"join"),b("join",ops(drop,Op.CONSUME)));
            boolean expected=(left&~live)==0&&left==right&&drop==(live&~left);
            need(accepted(graph)==expected);cases++;if(expected)pos++;
        }
        // Older owner may move before a newer owner is dropped: not strict LIFO.
        need(accepted(List.of(b("entry",ops(3,Op.ACQUIRE),"move"),b("move",List.of(new Instruction(Op.CONSUME,"a"),new Instruction(Op.ACQUIRE,"c")),"done"),b("done",ops(6,Op.CONSUME)))));
        need(!accepted(List.of(b("entry",List.of(),"missing"))));
        need(!accepted(List.of(b("entry",List.of(),"end","end"),b("end",List.of()))));
        need(!accepted(List.of(b("entry",List.of()),b("unreachable",List.of()))));
        need(!accepted(List.of(b("entry",ops(1,Op.USE)))));
        need(!accepted(List.of(b("entry",ops(1,Op.ACQUIRE)))));
        need(cases==4096&&pos==27);
        System.out.printf("CBC_NORMAL_CFG_PASS cases=%d positive=%d negative=%d controls=6%n",cases,pos,cases-pos);
    }
}
