package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;

/** Rank certificate for the same immutable, restricted unified MIR graph.
 * Bounds internal pending transitions, not wall-clock time or source completeness. */
public final class CbcRankedExitMirV1 {
    private CbcRankedExitMirV1() {}
    public static final class Checked {
        private final CbcUnifiedExitMirV1.Checked unified;
        private final Map<String,Integer> ranks;
        private Checked(CbcUnifiedExitMirV1.Checked unified,Map<String,Integer> ranks){this.unified=unified;this.ranks=ranks;}
        public CbcUnifiedExitMirV1.Checked unified(){return unified;}
        public Map<String,Integer> ranks(){return ranks;}
        public int maxPendingTransitions(){return ranks.values().stream().mapToInt(Integer::intValue).max().orElse(0);}
    }
    public static Checked validate(List<Symbol> symbols,List<TypedNode> nodes,String entry,Set<String> declared){
        var unified=CbcUnifiedExitMirV1.validate(symbols,nodes,entry,declared);
        var graph=unified.nominal().graph();
        var ranks=generate(graph);
        if(!check(unified,ranks))throw bad("invalid generated certificate");
        return new Checked(unified,ranks);
    }
    private static boolean pending(Node n){return n.channel()!=Channel.NORMAL;}
    private static Map<String,Integer> generate(CbcCheckedExitMirV1.Verified graph){
        Map<String,Integer> remaining=new HashMap<>(),ranks=new HashMap<>();
        Map<String,List<String>> predecessors=new HashMap<>();
        for(Node n:graph.nodes())if(pending(n)){
            remaining.put(n.id(),0);ranks.put(n.id(),0);predecessors.put(n.id(),new ArrayList<>());
        }
        for(Node n:graph.nodes())if(pending(n))for(Edge e:n.edges())if(remaining.containsKey(e.target())){
            remaining.merge(n.id(),1,Integer::sum);predecessors.get(e.target()).add(n.id());
        }
        Deque<String> queue=new ArrayDeque<>();remaining.forEach((id,count)->{if(count==0)queue.add(id);});
        int visited=0;
        while(!queue.isEmpty()){
            String id=queue.removeFirst();visited++;
            for(String pred:predecessors.get(id)){
                ranks.merge(pred,ranks.get(id)+1,Math::max);
                if(remaining.merge(pred,-1,Integer::sum)==0)queue.add(pred);
            }
        }
        if(visited!=remaining.size())throw bad("pending cycle");
        return Map.copyOf(ranks);
    }
    /** Independently check supplied ranks against this particular verified graph. */
    public static boolean check(CbcUnifiedExitMirV1.Checked unified,Map<String,Integer> input){
        if(unified==null||input==null||input.size()>MAX_BLOCKS)return false;
        final Map<String,Integer> ranks;
        try{ranks=Map.copyOf(input);}catch(NullPointerException e){return false;}
        var nodes=unified.nominal().graph().nodes();
        int count=0;
        for(Node n:nodes)if(pending(n))count++;
        if(ranks.size()!=count)return false;
        for(Node n:nodes){
            Integer rank=ranks.get(n.id());
            if(!pending(n)){if(rank!=null)return false;continue;}
            if(rank==null||rank<0||rank>=count)return false;
            for(Edge e:n.edges()){
                Integer target=ranks.get(e.target());
                if(target!=null&&rank<=target)return false;
            }
        }
        return true;
    }
    private static IllegalArgumentException bad(String m){return new IllegalArgumentException("E_CBC_RANK: "+m);}
}
