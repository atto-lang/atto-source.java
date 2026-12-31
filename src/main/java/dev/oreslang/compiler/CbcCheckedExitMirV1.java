package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;

/** Restricted typed-exit CFG admission. Handler edges are trusted producer
 * assertions, not proof of nominal matching, source completeness or lowering. */
public final class CbcCheckedExitMirV1 {
    private CbcCheckedExitMirV1() {}
    public enum Channel { NORMAL, THROW, RAISE, CANCEL, PANIC }
    public enum Event { KEEP, THROW, RAISE, CANCEL, PANIC, HANDLE_THROW, HANDLE_RAISE }
    public enum Exit { NONE, RETURN, CANCELLED, PANICKED }
    public record Edge(String target, Event event) {
        public Edge { Objects.requireNonNull(target); Objects.requireNonNull(event); }
    }
    public record Node(String id, Channel channel, List<Instruction> operations, List<Edge> edges, Exit exit) {
        public Node {
            Objects.requireNonNull(channel); Objects.requireNonNull(exit);
            if(operations.size()>MAX_OPS||edges.size()>MAX_BLOCKS)throw bad("node budget");
            operations=List.copyOf(operations); edges=List.copyOf(edges);
        }
    }
    public static final class Verified {
        private final CbcOwnershipMirV1.Verified ownership;
        private final List<Node> nodes;
        private Verified(CbcOwnershipMirV1.Verified ownership,List<Node> nodes){this.ownership=ownership;this.nodes=nodes;}
        public CbcOwnershipMirV1.Verified ownership(){return ownership;}
        public List<Node> nodes(){return nodes;}
    }
    private static Channel next(Channel c,Event e){
        if(e==Event.KEEP)return c;
        if(e==Event.HANDLE_THROW&&c==Channel.THROW||e==Event.HANDLE_RAISE&&c==Channel.RAISE)return Channel.NORMAL;
        if(c==Channel.NORMAL)return switch(e){
            case THROW->Channel.THROW;case RAISE->Channel.RAISE;case CANCEL->Channel.CANCEL;case PANIC->Channel.PANIC;
            default->throw bad("invalid handler");
        };
        throw bad("invalid pending-channel transition");
    }
    public static Verified validate(List<Symbol> symbols,List<Node> input,String entry){
        if(input.size()>MAX_BLOCKS)throw bad("CFG budget");
        List<Node> nodes=List.copyOf(input);
        Map<String,Node> map=new HashMap<>();long edges=0,ops=0;
        for(Node n:nodes){
            if(map.putIfAbsent(n.id(),n)!=null)throw bad("duplicate node");
            edges+=n.edges().size();ops+=n.operations().size();
            if(edges>MAX_EDGES||ops>MAX_OPS)throw bad("CFG work budget");
        }
        if(!map.containsKey(entry)||map.get(entry).channel()!=Channel.NORMAL)throw bad("entry channel");
        List<Block> blocks=new ArrayList<>();Map<String,Integer> pending=new HashMap<>();
        for(Node n:nodes)if(n.channel()!=Channel.NORMAL)pending.put(n.id(),0);
        for(Node n:nodes){
            if(n.edges().isEmpty()){
                boolean valid=switch(n.channel()){
                    case NORMAL->n.exit()==Exit.RETURN;case CANCEL->n.exit()==Exit.CANCELLED;case PANIC->n.exit()==Exit.PANICKED;
                    case THROW,RAISE->false;
                };
                if(!valid)throw bad("unhandled channel or invalid terminal");
            }else if(n.exit()!=Exit.NONE)throw bad("nonterminal exit");
            for(Edge e:n.edges()){
                Node t=map.get(e.target());
                if(t==null||t.channel()!=next(n.channel(),e.event()))throw bad("invalid edge channel");
                if(pending.containsKey(n.id())&&pending.containsKey(t.id()))pending.merge(t.id(),1,Integer::sum);
            }
            blocks.add(new Block(n.id(),n.operations(),n.edges().stream().map(Edge::target).toList()));
        }
        // Require finite pending disposition in this conservative graph model.
        // Normal loops remain legal; no general runtime liveness claim.
        Deque<String> queue=new ArrayDeque<>();pending.forEach((id,d)->{if(d==0)queue.add(id);});
        int visited=0;
        while(!queue.isEmpty()){
            Node n=map.get(queue.removeFirst());visited++;
            for(Edge e:n.edges())if(pending.containsKey(e.target())&&pending.merge(e.target(),-1,Integer::sum)==0)queue.add(e.target());
        }
        if(visited!=pending.size())throw bad("pending-channel cycle");
        return new Verified(CbcOwnershipMirV1.validate(symbols,blocks,entry),nodes);
    }
    private static IllegalArgumentException bad(String m){return new IllegalArgumentException("E_CBC_EXIT: "+m);}
}
