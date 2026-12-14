package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Kind;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Node;

/** Independent forward-DAG path enumeration against the actual wire encoder. */
public final class VerifyObligationIssueWire {
    private static final String SOURCE="a".repeat(64);
    private static int cases, accepted, rejected, transfers;
    private static void check(boolean ok){if(!ok)throw new AssertionError("wire/oracle mismatch");}
    private static void walk(List<Node> nodes,int id,int last,List<Set<Integer>> origins){
        var node=nodes.get(id);
        if(node.kind()==Kind.THROW||node.kind()==Kind.RAISE)last=id;
        if(node.kind()==Kind.PROPAGATE)origins.get(id).add(last);
        for(int t:node.targets())walk(nodes,t,last,origins);
    }
    private static void compare(List<Node> nodes){
        var origins=new ArrayList<Set<Integer>>();
        var hints=new HashMap<Integer,String>();
        var slots=new HashMap<Integer,Integer>();
        for(int i=0;i<nodes.size();i++){
            origins.add(new HashSet<>());
            if(nodes.get(i).kind()==Kind.THROW||nodes.get(i).kind()==Kind.RAISE){
                slots.put(i,slots.size());hints.put(i,"Error");
            }
        }
        walk(nodes,0,-1,origins);
        boolean valid=true;
        for(int i=0;i<nodes.size();i++)if(nodes.get(i).kind()==Kind.PROPAGATE)
            valid &= origins.get(i).size()==1&&!origins.get(i).contains(-1);
        for(var boundary:ExceptionalPathSidecarV1.Boundary.values()){
            cases++;
            ExceptionalObligationSidecarV1.Bundle bundle;
            try {bundle=ExceptionalObligationSidecarV1.encode("parent",0,0,boundary,SOURCE,nodes,hints);}
            catch(IllegalArgumentException e){check(!valid);rejected++;continue;}
            check(valid);accepted++;
            check(bundle.path().equals(ExceptionalPathSidecarV1.encode("parent",0,0,boundary,nodes)));
            var rows=bundle.obligations().lines().toList();
            check(rows.getFirst().equals("atto-path-obligations-v1\t"+ExceptionalSiteSidecarV1.digest(bundle.path())+"\tPARTIAL"));
            check(rows.size()==2+slots.size()+nodes.size());
            for(int i=0;i<nodes.size();i++){
                String action=switch(nodes.get(i).kind()){
                    case STEP->"PASS";
                    case THROW,RAISE->"ISSUE\t"+slots.get(i);
                    case RETURN->"RETURN";
                    case PROPAGATE->{transfers++;yield "TRANSFER\t"+slots.get(origins.get(i).iterator().next());}
                    case GAP->"GAP";
                    case PANIC->"PANIC";
                    default->throw new AssertionError();
                };
                check(rows.get(1+slots.size()+i).equals("N\t"+i+"\t"+action));
            }
            check(rows.getLast().equals("Z\t"+slots.size()+"\t"+nodes.size()));
        }
    }
    private static void generate(List<Node> nodes,int n){
        if(nodes.size()==n){compare(nodes);return;}
        int i=nodes.size();
        for(Kind k:List.of(Kind.RETURN,Kind.PROPAGATE,Kind.GAP,Kind.PANIC)){
            nodes.add(new Node(k,List.of()));generate(nodes,n);nodes.removeLast();
        }
        for(int mask=1;mask<(1<<(n-i-1));mask++){
            var targets=new ArrayList<Integer>();
            for(int j=i+1;j<n;j++)if((mask&(1<<(j-i-1)))!=0)targets.add(j);
            for(Kind k:List.of(Kind.STEP,Kind.THROW,Kind.RAISE)){
                nodes.add(new Node(k,targets));generate(nodes,n);nodes.removeLast();
            }
        }
    }
    private static void reject(List<Node> nodes,Map<Integer,String> hints){
        try {ExceptionalObligationSidecarV1.encode("parent",0,0,ExceptionalPathSidecarV1.Boundary.CLOSED,SOURCE,nodes,hints);}
        catch(IllegalArgumentException e){return;}
        throw new AssertionError("invalid input admitted");
    }
    public static void main(String[] args){
        generate(new ArrayList<>(),4);
        reject(List.of(new Node(Kind.THROW,List.of(1)),new Node(Kind.RETURN,List.of())),Map.of());
        reject(List.of(new Node(Kind.ERR,List.of(1)),new Node(Kind.RETURN,List.of())),Map.of(0,"Error"));
        reject(List.of(new Node(Kind.RETURN,List.of())),Map.of(0,"Error"));
        reject(List.of(new Node(Kind.STEP,List.of(1,1)),new Node(Kind.RETURN,List.of())),Map.of());
        System.out.printf("PASS %d graphs/boundaries, %d admitted, %d rejected, %d transfer rows, 4 controls%n",cases,accepted,rejected,transfers);
    }
}
