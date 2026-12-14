package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;

/** Reuse only the rank predicate, on a newly and independently verified MIR.
 * No reuse of ownership, effects, source correspondence or canonical minimality. */
public final class CbcRankReuseV1 {
    private CbcRankReuseV1() {}
    private record Arc(String from,String to) {}
    public static final class Reused {
        private final CbcUnifiedExitMirV1.Checked graph;
        private final Map<String,Integer> ranks;
        private final int checkedNewEdges;
        private Reused(CbcUnifiedExitMirV1.Checked graph,Map<String,Integer> ranks,int checkedNewEdges){
            this.graph=graph;this.ranks=ranks;this.checkedNewEdges=checkedNewEdges;
        }
        public CbcUnifiedExitMirV1.Checked graph(){return graph;}
        public Map<String,Integer> ranks(){return ranks;}
        public int checkedNewEdges(){return checkedNewEdges;}
    }
    private static Set<String> pending(CbcUnifiedExitMirV1.Checked graph){
        Set<String> ids=new HashSet<>();
        for(Node n:graph.nominal().graph().nodes())if(n.channel()!=Channel.NORMAL)ids.add(n.id());
        return ids;
    }
    public static Optional<Reused> tryReuse(CbcRankedExitMirV1.Checked previous,CbcUnifiedExitMirV1.Checked current){
        if(previous==null||current==null)return Optional.empty();
        var ranks=previous.ranks();
        var ids=pending(current);
        if(!ids.equals(ranks.keySet()))return Optional.empty();
        // Previous is an immutable, constructor-restricted certificate. Its
        // rank domain and every old pending edge were already checked.
        Set<Arc> old=new HashSet<>();
        for(Node n:previous.unified().nominal().graph().nodes())if(ids.contains(n.id()))
            for(Edge e:n.edges())if(ids.contains(e.target()))old.add(new Arc(n.id(),e.target()));
        int checked=0;
        for(Node n:current.nominal().graph().nodes())if(ids.contains(n.id()))
            for(Edge e:n.edges())if(ids.contains(e.target())&&!old.contains(new Arc(n.id(),e.target()))){
                checked++;
                if(ranks.get(n.id())<=ranks.get(e.target()))return Optional.empty();
            }
        return Optional.of(new Reused(current,ranks,checked));
    }
}
