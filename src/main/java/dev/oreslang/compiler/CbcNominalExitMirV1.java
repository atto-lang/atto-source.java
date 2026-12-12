package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;

/** Exact nominal error tags on a checked pending-channel graph. Empty tag
 * means no recoverable error. Tags are producer facts, not source inference. */
public final class CbcNominalExitMirV1 {
    private CbcNominalExitMirV1() {}
    public record TypedNode(Node node, String pending, List<String> edgeTags) {
        public TypedNode {
            Objects.requireNonNull(node); Objects.requireNonNull(pending);
            if(edgeTags==null||edgeTags.size()!=node.edges().size())throw bad("edge tags");
            edgeTags=List.copyOf(edgeTags);
        }
    }
    public static final class Checked {
        private final CbcCheckedExitMirV1.Verified graph;
        private final List<TypedNode> nodes;
        private final Set<String> types;
        private Checked(CbcCheckedExitMirV1.Verified graph,List<TypedNode> nodes,Set<String> types){
            this.graph=graph;this.nodes=nodes;this.types=types;
        }
        public CbcCheckedExitMirV1.Verified graph(){return graph;}
        public List<TypedNode> nodes(){return nodes;}
        public Set<String> types(){return types;}
    }
    public static Checked validate(List<Symbol> symbols,List<TypedNode> input,String entry,Set<String> declared){
        if(input==null||input.size()>MAX_BLOCKS||declared==null||declared.size()>MAX_SYMBOLS)throw bad("budget");
        var nodes=List.copyOf(input);var types=Set.copyOf(declared);
        for(String t:types)if(t.isBlank()||t.length()>MAX_ID)throw bad("invalid error identity");
        var graph=CbcCheckedExitMirV1.validate(symbols,nodes.stream().map(TypedNode::node).toList(),entry);
        Map<String,TypedNode> byId=new HashMap<>();
        for(TypedNode n:nodes){
            boolean recoverable=n.node().channel()==Channel.THROW||n.node().channel()==Channel.RAISE;
            if(recoverable?!types.contains(n.pending()):!n.pending().isEmpty())throw bad("pending tag");
            byId.put(n.node().id(),n);
        }
        for(TypedNode n:nodes)for(int i=0;i<n.node().edges().size();i++){
            Edge e=n.node().edges().get(i);String tag=n.edgeTags().get(i),dest=byId.get(e.target()).pending();
            boolean valid=switch(e.event()){
                case THROW,RAISE -> types.contains(tag)&&tag.equals(dest);
                case HANDLE_THROW,HANDLE_RAISE -> types.contains(tag)&&tag.equals(n.pending());
                case KEEP -> tag.isEmpty()&&n.pending().equals(dest);
                case CANCEL,PANIC -> tag.isEmpty();
            };
            if(!valid)throw bad("error identity mismatch: "+e.event());
        }
        return new Checked(graph,nodes,types);
    }
    private static IllegalArgumentException bad(String m){return new IllegalArgumentException("E_CBC_NOMINAL_EXIT: "+m);}
}
