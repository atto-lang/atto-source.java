package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
public final class CbcRankedExitMirV1Probe {
    static void need(boolean b){if(!b)throw new AssertionError();}
    static TypedNode n(String id,Channel c,String tag,List<Edge> edges,List<String> tags,Exit exit){return new TypedNode(new Node(id,c,List.of(),edges,exit),tag,tags);}
    static List<TypedNode> graph(int mask){
        var nodes=new ArrayList<TypedNode>();var start=new ArrayList<Edge>();
        for(int i=0;i<4;i++)start.add(new Edge("p"+i,Event.THROW));
        nodes.add(n("entry",Channel.NORMAL,"",start,Collections.nCopies(4,"A"),Exit.NONE));
        for(int i=0;i<4;i++){
            var edges=new ArrayList<Edge>();var tags=new ArrayList<String>();
            for(int j=0;j<4;j++)if((mask&(1<<(4*i+j)))!=0){edges.add(new Edge("p"+j,Event.KEEP));tags.add("");}
            edges.add(new Edge("done",Event.HANDLE_THROW));tags.add("A");
            nodes.add(n("p"+i,Channel.THROW,"A",edges,tags,Exit.NONE));
        }
        nodes.add(n("done",Channel.NORMAL,"",List.of(),List.of(),Exit.RETURN));return nodes;
    }
    static boolean cyclic(int mask){
        boolean[][] reach=new boolean[4][4];for(int i=0;i<4;i++)for(int j=0;j<4;j++)reach[i][j]=(mask&(1<<(4*i+j)))!=0;
        for(int k=0;k<4;k++)for(int i=0;i<4;i++)for(int j=0;j<4;j++)reach[i][j]|=reach[i][k]&&reach[k][j];
        for(int i=0;i<4;i++)if(reach[i][i])return true;return false;
    }
    // Independent path enumeration, called only on acyclic graphs.
    static int longest(int mask,int i){int best=0;for(int j=0;j<4;j++)if((mask&(1<<(4*i+j)))!=0)best=Math.max(best,1+longest(mask,j));return best;}
    public static void main(String[] args){
        int dags=0,cycles=0,candidates=0,valid=0;
        for(int mask=0;mask<65536;mask++){
            boolean cycle=cyclic(mask);CbcRankedExitMirV1.Checked checked=null;
            try{checked=CbcRankedExitMirV1.validate(List.of(),graph(mask),"entry",Set.of("A"));}catch(IllegalArgumentException e){need(cycle);}
            need((checked==null)==cycle);if(cycle){cycles++;continue;}dags++;
            int max=0;for(int i=0;i<4;i++){int r=longest(mask,i);need(checked.ranks().get("p"+i)==r);max=Math.max(max,r);}need(checked.maxPendingTransitions()==max);
            for(int code=0;code<256;code++){
                int[] rank=new int[4];var proposed=new HashMap<String,Integer>();
                for(int i=0;i<4;i++){rank[i]=(code>>(2*i))&3;proposed.put("p"+i,rank[i]);}
                boolean expected=true;for(int i=0;i<4;i++)for(int j=0;j<4;j++)if((mask&(1<<(4*i+j)))!=0&&rank[i]<=rank[j])expected=false;
                need(CbcRankedExitMirV1.check(checked.unified(),proposed)==expected);candidates++;if(expected)valid++;
            }
        }
        var c=CbcRankedExitMirV1.validate(List.of(),graph(0),"entry",Set.of("A"));
        var p=new HashMap<>(c.ranks());p.remove("p0");need(!CbcRankedExitMirV1.check(c.unified(),p));
        p=new HashMap<>(c.ranks());p.remove("p0");p.put("entry",0);need(!CbcRankedExitMirV1.check(c.unified(),p));
        p=new HashMap<>(c.ranks());p.put("p0",-1);need(!CbcRankedExitMirV1.check(c.unified(),p));
        p=new HashMap<>(c.ranks());p.put("p0",4);need(!CbcRankedExitMirV1.check(c.unified(),p));
        p=new HashMap<>(c.ranks());p.put("p0",null);need(!CbcRankedExitMirV1.check(c.unified(),p));
        try{c.ranks().put("p0",3);throw new AssertionError();}catch(UnsupportedOperationException expected){}
        need(dags==543&&cycles==64993&&candidates==139008);
        System.out.printf("CBC_RANKED_EXIT_PASS graphs=65536 dags=%d cycles=%d certificates=%d valid=%d controls=6%n",dags,cycles,candidates,valid);
    }
}
