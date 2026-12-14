package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
public final class CbcRankReuseV1Probe {
    static void need(boolean b){if(!b)throw new AssertionError();}
    record Case(int mask,CbcRankedExitMirV1.Checked checked){}
    public static void main(String[] args){
        boolean trace=args.length==1&&args[0].equals("--trace");
        if(args.length!=0&&!trace)throw new IllegalArgumentException("mode");
        var dags=new ArrayList<Case>();
        for(int m=0;m<65536;m++)if(!CbcRankedExitMirV1Probe.cyclic(m))
            dags.add(new Case(m,CbcRankedExitMirV1.validate(List.of(),CbcRankedExitMirV1Probe.graph(m),"entry",Set.of("A"))));
        int cases=0,reused=0,deletion=0,added=0;
        for(var a:dags)for(var b:dags){
            var current=b.checked().unified();
            var result=CbcRankReuseV1.tryReuse(a.checked(),current);
            boolean expected=CbcRankedExitMirV1.check(current,a.checked().ranks());
            need(result.isPresent()==expected);cases++;
            if((b.mask()&~a.mask())==0){need(result.isPresent());deletion++;}
            if(trace)System.out.printf("%d\t%d\t%d\t%d%n",a.mask(),b.mask(),result.isPresent()?1:0,result.map(CbcRankReuseV1.Reused::checkedNewEdges).orElse(-1));
            if(result.isPresent()){
                reused++;var r=result.orElseThrow();
                need(r.graph()==current&&r.ranks().equals(a.checked().ranks()));
                need(r.checkedNewEdges()==Integer.bitCount(b.mask()&~a.mask()));
                added+=r.checkedNewEdges();
            }
        }
        var a=dags.getFirst().checked();
        var normal=CbcUnifiedExitMirV1.validate(List.of(),List.of(new TypedNode(new Node("entry",Channel.NORMAL,List.of(),List.of(),Exit.RETURN),"",List.of())),"entry",Set.of());
        need(CbcRankReuseV1.tryReuse(a,normal).isEmpty());
        // Same domain cardinality, different identity must not be reused.
        var renamed=new ArrayList<TypedNode>();
        for(var t:CbcRankedExitMirV1Probe.graph(0)){
            var n=t.node();renamed.add(new TypedNode(new Node(n.id().equals("p0")?"q0":n.id(),n.channel(),n.operations(),n.edges().stream().map(e->new Edge(e.target().equals("p0")?"q0":e.target(),e.event())).toList(),n.exit()),t.pending(),t.edgeTags()));
        }
        var b=CbcUnifiedExitMirV1.validate(List.of(),renamed,"entry",Set.of("A"));
        need(CbcRankReuseV1.tryReuse(a,b).isEmpty());
        need(CbcRankReuseV1.tryReuse(null,normal).isEmpty());
        need(CbcRankReuseV1.tryReuse(a,null).isEmpty());
        try{CbcRankReuseV1.tryReuse(a,a.unified()).orElseThrow().ranks().put("p0",3);throw new AssertionError();}catch(UnsupportedOperationException expected){}
        need(cases==294849);
        if(!trace)System.out.printf("CBC_RANK_REUSE_PASS pairs=%d reused=%d invalidated=%d deletion_only=%d checked_added_edges=%d controls=5%n",cases,reused,cases-reused,deletion,added);
    }
}
