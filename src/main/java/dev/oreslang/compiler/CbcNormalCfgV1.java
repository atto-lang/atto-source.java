package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;

/** Effect-free affine plan projection; no exceptional source support implied. */
final class CbcNormalCfgV1 {
    private CbcNormalCfgV1() {}
    static CbcOwnershipMirV1.Verified validate(List<Symbol> symbols,List<Block> blocks,String entry){
        if(blocks==null||blocks.size()>MAX_BLOCKS)throw new IllegalArgumentException("E_CBC_NORMAL: graph budget");
        List<TypedNode> nodes=new ArrayList<>();
        long edges=0,ops=0;
        for(Block b:List.copyOf(blocks)){
            edges+=b.successors().size();ops+=b.instructions().size();
            if(edges>MAX_EDGES||ops>MAX_OPS)throw new IllegalArgumentException("E_CBC_NORMAL: work budget");
            var outgoing=b.successors().stream().map(s->new Edge(s,Event.KEEP)).toList();
            var exit=outgoing.isEmpty()?Exit.RETURN:Exit.NONE;
            nodes.add(new TypedNode(new Node(b.id(),Channel.NORMAL,b.instructions(),outgoing,exit),"",Collections.nCopies(outgoing.size(),"")));
        }
        return CbcNominalExitMirV1.validate(symbols,nodes,entry,Set.of()).graph().ownership();
    }
}
