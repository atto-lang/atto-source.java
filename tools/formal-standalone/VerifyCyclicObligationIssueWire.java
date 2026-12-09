package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Kind;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Node;

/** Independent fixed-point oracle for cyclic structural most-recent origins. */
public final class VerifyCyclicObligationIssueWire {
    private record History(int node, int last) {}
    private static int cases, accepted, rejected, transfers;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("cyclic wire/oracle mismatch"); }
    private static void compare(List<Node> graph) {
        var slots = new HashMap<Integer,Integer>();
        var hints = new HashMap<Integer,String>();
        for (int i=0;i<graph.size();i++) {
            if (graph.get(i).kind()==Kind.THROW || graph.get(i).kind()==Kind.RAISE) {
                slots.put(i,slots.size()); hints.put(i,"Error");
            }
        }
        // Explicit (node,last-origin) histories, repeated set relaxation;
        // never call the producer's packed-mask or work-queue implementation.
        Set<History> seen=new HashSet<>(); seen.add(new History(0,-1));
        boolean changed;
        do {
            changed=false;
            for (var h:List.copyOf(seen)) {
                int last=slots.containsKey(h.node())?h.node():h.last();
                for (int t:graph.get(h.node()).targets()) changed|=seen.add(new History(t,last));
            }
        } while(changed);
        var expected=new HashMap<Integer,Integer>(); boolean valid=true;
        for(int i=0;i<graph.size();i++) if(graph.get(i).kind()==Kind.PROPAGATE) {
            int id=i;
            var origins=seen.stream().filter(h->h.node()==id).map(History::last).collect(java.util.stream.Collectors.toSet());
            if(origins.size()!=1 || origins.contains(-1))valid=false;
            else expected.put(i,slots.get(origins.iterator().next()));
        }
        for(var boundary:ExceptionalPathSidecarV1.Boundary.values()) {
            cases++;
            ExceptionalObligationSidecarV1.Bundle bundle;
            try { bundle=ExceptionalObligationSidecarV1.encode("synthetic",0,0,boundary,"a".repeat(64),graph,hints); }
            catch(IllegalArgumentException ex) {
                check(!valid && "E_ERROR_OBLIGATION_AMBIGUOUS_TRANSFER".equals(ex.getMessage())); rejected++; continue;
            }
            check(valid); accepted++;
            check(bundle.path().equals(ExceptionalPathSidecarV1.encode("synthetic",0,0,boundary,graph)));
            var rows=bundle.obligations().lines().toList();
            check(rows.size()==2+slots.size()+graph.size());
            for(var e:expected.entrySet()) {
                check(rows.get(1+slots.size()+e.getKey()).equals("N\t"+e.getKey()+"\tTRANSFER\t"+e.getValue())); transfers++;
            }
        }
    }
    public static void main(String[] args) {
        var choices=new ArrayList<Node>();
        for(var k:List.of(Kind.RETURN,Kind.PROPAGATE,Kind.GAP,Kind.PANIC)) choices.add(new Node(k,List.of()));
        for(int mask=1;mask<8;mask++) {
            var targets=new ArrayList<Integer>();
            for(int t=0;t<3;t++)if((mask&(1<<t))!=0)targets.add(t);
            for(var k:List.of(Kind.STEP,Kind.THROW,Kind.RAISE))choices.add(new Node(k,targets));
        }
        for(var a:choices)for(var b:choices)for(var k:List.of(Kind.RETURN,Kind.PROPAGATE,Kind.GAP,Kind.PANIC))compare(List.of(a,b,new Node(k,List.of())));
        check(cases==5000 && accepted+rejected==cases && transfers>0 && rejected>0);
        System.out.printf("PASS %d cyclic-capable graphs/boundaries, %d admitted, %d rejected, %d transfer rows%n",cases,accepted,rejected,transfers);
    }
}
