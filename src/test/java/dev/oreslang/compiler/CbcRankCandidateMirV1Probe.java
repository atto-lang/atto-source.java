package dev.oreslang.compiler;
import java.util.*;
import java.nio.ByteBuffer;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
public final class CbcRankCandidateMirV1Probe {
    static final String SOURCE="a".repeat(64), COMPILER="b".repeat(64), CONFIG="c".repeat(64);
    static void need(boolean b){if(!b)throw new AssertionError();}
    static void denied(Runnable r){try{r.run();throw new AssertionError("accepted invalid candidate");}catch(IllegalArgumentException expected){}}
    static TypedNode n(String id,Channel c,String tag,List<Instruction> ops,Exit exit,String target,Event event,String edgeTag){
        return new TypedNode(new Node(id,c,ops,target==null?List.of():List.of(new Edge(target,event)),exit),tag,target==null?List.of():List.of(edgeTag));
    }
    static CbcRankedExitMirV1.Checked graph(String tag,String slot,boolean reverse){
        var nodes=new ArrayList<>(List.of(n("entry",Channel.NORMAL,"",List.of(new Instruction(Op.ACQUIRE,slot)),Exit.NONE,"p0",Event.THROW,tag),
            n("p0",Channel.THROW,tag,List.of(),Exit.NONE,"p1",Event.KEEP,""),
            n("p1",Channel.THROW,tag,List.of(new Instruction(Op.CONSUME,slot)),Exit.NONE,"done",Event.HANDLE_THROW,tag),
            n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null)));
        if(reverse)Collections.reverse(nodes);
        return CbcRankedExitMirV1.validate(List.of(new Symbol(slot,Type.RESOURCE)),nodes,"entry",Set.of("A","B"));
    }
    public static void main(String[] args){
        var g=graph("A","a",false);var wire=CbcRankCandidateMirV1.export(g,SOURCE,COMPILER,CONFIG);
        need(CbcRankCandidateMirV1.recheck(g.unified(),wire,SOURCE,COMPILER,CONFIG).equals(g.ranks()));
        need(Arrays.equals(wire,CbcRankCandidateMirV1.export(graph("A","a",false),SOURCE,COMPILER,CONFIG)));
        for(var changed:List.of(graph("B","a",false),graph("A","b",false),graph("A","a",true)))
            denied(()->CbcRankCandidateMirV1.recheck(changed.unified(),wire,SOURCE,COMPILER,CONFIG));
        String wrong="d".repeat(64);
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),wire,wrong,COMPILER,CONFIG));
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),wire,SOURCE,wrong,CONFIG));
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),wire,SOURCE,COMPILER,wrong));
        byte[] normal=wire.clone();ByteBuffer.wrap(normal).putInt(140,0);
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),normal,SOURCE,COMPILER,CONFIG));
        byte[] equal=wire.clone();ByteBuffer.wrap(equal).putInt(144,0);
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),equal,SOURCE,COMPILER,CONFIG));
        byte[] missing=wire.clone();ByteBuffer.wrap(missing).putInt(144,-1);
        denied(()->CbcRankCandidateMirV1.recheck(g.unified(),missing,SOURCE,COMPILER,CONFIG));
        try{CbcRankCandidateMirV1.recheck(g.unified(),wire,SOURCE,COMPILER,CONFIG).put("p0",0);throw new AssertionError();}catch(UnsupportedOperationException expected){}
        System.out.println("CBC_RANK_MIR_WIRE_PASS positive=2 negative=9 immutable=1");
    }
}
