package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;

/** Candidate edge-explicit resource-slot admission; not source effect inference. */
public final class CbcExitMirV1 {
    private CbcExitMirV1() {}
    public enum Kind { NEXT, RETURN, THROW, RAISE, PANIC, CANCEL }
    public enum Role { ORDINARY, THROW_HANDLER, RAISE_HANDLER }
    public record Edge(Kind kind, String target, List<String> cleanup) {
        public Edge {
            if(kind==null || cleanup==null || cleanup.size()>MAX_SYMBOLS) throw bad("edge shape");
            cleanup=List.copyOf(cleanup);
        }
    }
    public record Node(String id, Role role, List<Instruction> instructions, List<Edge> exits) {
        public Node {
            if(id==null || id.isBlank() || id.length()>MAX_ID || role==null || instructions==null || exits==null
                    || instructions.size()>MAX_OPS || exits.isEmpty() || exits.size()>MAX_BLOCKS) throw bad("node shape");
            instructions=List.copyOf(instructions); exits=List.copyOf(exits);
        }
    }
    public static final class Checked {
        private final List<Node> nodes;
        private final Verified projection;
        private Checked(List<Node> nodes, Verified projection) { this.nodes=List.copyOf(nodes);this.projection=projection; }
        public List<Node> nodes(){return nodes;}
        public Verified projection(){return projection;}
    }
    public static Checked validate(List<Symbol> symbols,List<Node> input,String entry){
        if(input==null || input.size()>MAX_BLOCKS || symbols==null || symbols.size()>MAX_SYMBOLS) throw bad("graph budget");
        List<Node> nodes=List.copyOf(input);
        Map<String,Integer> index=new HashMap<>();
        long blocks=nodes.size(), ops=0, edges=0;
        for(int i=0;i<nodes.size();i++){
            Node n=nodes.get(i);
            if(index.putIfAbsent(n.id(),i)!=null)throw bad("duplicate node");
            blocks+=n.exits().size();ops+=n.instructions().size();
            for(Edge e:n.exits()){ops+=e.cleanup().size();edges+=e.target()==null?1:2;}
            if(blocks>MAX_BLOCKS||ops>MAX_OPS||edges>MAX_EDGES)throw bad("projection budget");
        }
        Integer start=index.get(entry);
        if(start==null || nodes.get(start).role()!=Role.ORDINARY)throw bad("entry");
        List<Block> graph=new ArrayList<>();int edgeId=0;
        for(int i=0;i<nodes.size();i++){
            Node n=nodes.get(i);List<String> successors=new ArrayList<>();
            for(Edge e:n.exits()){
                Integer dest=e.target()==null?null:index.get(e.target());
                Role role=dest==null?null:nodes.get(dest).role();
                boolean legal=switch(e.kind()){
                    case NEXT -> role==Role.ORDINARY;
                    case THROW -> role==Role.THROW_HANDLER;
                    case RAISE -> role==Role.RAISE_HANDLER;
                    case RETURN,PANIC,CANCEL -> e.target()==null;
                };
                if(!legal)throw bad("invalid exit target: "+e.kind());
                String name="edge:"+edgeId++;successors.add(name);
                List<Instruction> cleanup=e.cleanup().stream().map(s->new Instruction(Op.CONSUME,s)).toList();
                graph.add(new Block(name,cleanup,dest==null?List.of():List.of("node:"+dest)));
            }
            graph.add(new Block("node:"+i,n.instructions(),successors));
        }
        return new Checked(nodes,CbcOwnershipMirV1.validate(symbols,graph,"node:"+start));
    }
    private static IllegalArgumentException bad(String message){return new IllegalArgumentException("E_CBC_EXIT: "+message);}
}
