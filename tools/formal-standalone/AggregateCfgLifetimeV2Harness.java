package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmissionV2.*;

/** Independent set-based recursive oracle; never uses implementation bit masks. */
final class AggregateCfgLifetimeV2Harness {
    private static final List<Loan> LOANS = List.of(
            new Loan(0, Kind.SHARED), new Loan(0, Kind.SHARED),
            new Loan(0, Kind.EXCLUSIVE), new Loan(1, Kind.EXCLUSIVE));
    private record Event(Op op, int owner, int loan) {}
    private record State(int at, Set<Integer> live, Set<Integer> borrowed) {}
    private static final List<Event> EVENTS = List.of(
            new Event(Op.NOP,-1,-1), new Event(Op.CREATE,0,-1), new Event(Op.CREATE,1,-1),
            new Event(Op.READ,0,-1), new Event(Op.READ,1,-1),
            new Event(Op.BORROW,0,0), new Event(Op.BORROW,0,1),
            new Event(Op.BORROW,0,2), new Event(Op.BORROW,1,3),
            new Event(Op.RELEASE,0,0), new Event(Op.RELEASE,0,1),
            new Event(Op.RELEASE,0,2), new Event(Op.RELEASE,1,3),
            new Event(Op.DROP,0,-1), new Event(Op.DROP,1,-1),
            new Event(Op.ESCAPE,0,-1), new Event(Op.SUSPEND,-1,-1),
            new Event(Op.READ_LOAN,0,0), new Event(Op.READ_LOAN,0,2),
            new Event(Op.READ_LOAN,1,3));
    private static Node node(Op op, int owner, int loan, Exit exit, Integer... next) {
        return new Node(op,owner,loan,exit,List.of(next));
    }
    private static Node event(Event e, Integer... next) {
        return node(e.op(),e.owner(),e.loan(),Exit.NONE,next);
    }
    private static Node end(Exit exit) { return node(Op.NOP,-1,-1,exit); }
    private static void require(boolean ok) { if (!ok) throw new AssertionError("V2 oracle mismatch"); }
    private static final class Oracle {
        final List<Node> graph;
        final List<Boolean> dynamic;
        final Set<State> seen = new HashSet<>();
        final Set<Integer> visited = new HashSet<>();
        final Storage[] storage = {Storage.UNUSED, Storage.UNUSED};
        boolean exit;
        Oracle(List<Node> graph, List<Boolean> dynamic) { this.graph=graph; this.dynamic=dynamic; }
        void rank(int i,Storage s) { if (storage[i].compareTo(s)<0) storage[i]=s; }
        void visit(int at, Set<Integer> live, Set<Integer> borrowed) {
            if (!seen.add(new State(at,Set.copyOf(live),Set.copyOf(borrowed)))) return;
            visited.add(at);
            var own=new HashSet<>(live);
            var held=new HashSet<>(borrowed);
            Node x=graph.get(at);
            int i=x.owner(), id=x.loan();
            boolean has=own.contains(i);
            List<Integer> matching=held.stream().filter(l->LOANS.get(l).owner()==i).toList();
            boolean unique=matching.stream().anyMatch(l->LOANS.get(l).kind()==Kind.EXCLUSIVE);
            switch(x.op()) {
                case NOP -> {}
                case CREATE -> {
                    if(!own.add(i)||!matching.isEmpty()) throw new IllegalStateException();
                    rank(i,dynamic.get(i)?Storage.ACTOR_HEAP:Storage.STACK);
                }
                case READ -> { if(!has||unique) throw new IllegalStateException(); }
                case BORROW -> {
                    if(!has||unique||held.contains(id)
                            ||(LOANS.get(id).kind()==Kind.EXCLUSIVE&&!matching.isEmpty())) throw new IllegalStateException();
                    held.add(id);
                }
                case READ_LOAN -> { if(!has||!held.contains(id)) throw new IllegalStateException(); }
                case RELEASE -> { if(!has||!held.remove(id)) throw new IllegalStateException(); }
                case DROP,ESCAPE -> {
                    if(!matching.isEmpty()||!own.remove(i)) throw new IllegalStateException();
                    if(x.op()==Op.ESCAPE) rank(i,Storage.ACTOR_HEAP);
                }
                case SUSPEND -> {
                    if(!held.isEmpty()) throw new IllegalStateException();
                    for(int j:own) rank(j,Storage.CONTINUATION);
                }
            }
            if(x.exit()!=Exit.NONE) {
                if(!own.isEmpty()||!held.isEmpty()) throw new IllegalStateException();
                exit=true;
            }
            for(int next:x.successors()) visit(next,own,held);
        }
        Plan result() {
            try {
                visit(0,Set.of(),Set.of());
                return exit&&visited.size()==graph.size()?new Plan(List.of(storage),seen.size()):null;
            } catch(IllegalStateException denied) { return null; }
        }
    }
    private static Plan actual(List<Node> graph,List<Boolean> dynamic) {
        try { return verify(dynamic,LOANS,graph,true); }
        catch(IllegalArgumentException denied) {
            require(denied.getMessage().startsWith("E_AGGREGATE_CFG_LIFETIME_V2:"));
            return null;
        }
    }
    private static Plan both(List<Node> graph,List<Boolean> dynamic) {
        var want=new Oracle(graph,dynamic).result();
        var got=actual(graph,dynamic);
        require(java.util.Objects.equals(want,got));
        return got;
    }
    private static void accepted(List<Node> graph) { require(both(graph,List.of(false,false))!=null); }
    private static void denied(List<Node> graph) { require(both(graph,List.of(false,false))==null); }
    private static List<Node> chain(Event... events) {
        var graph=new ArrayList<Node>();
        for(int i=0;i<events.length;i++) graph.add(event(events[i],i+1));
        graph.add(end(Exit.NORMAL));
        return graph;
    }
    private static Event e(int i) { return EVENTS.get(i); }
    public static void main(String[] args) {
        long cases=0, admitted=0, rejected=0;
        // Two live parameters at entry; variable events, optional cyclic edges,
        // then mandatory retirement. The oracle compares reachability and rank.
        for(int a=0;a<EVENTS.size();a++)for(int b=0;b<EVENTS.size();b++)
        for(int c=0;c<EVENTS.size();c++)for(int back=0;back<4;back++)
        for(int flags=0;flags<4;flags++) {
            var g=List.of(event(e(1),1),event(e(2),2),
                    (back&1)==0?event(e(a),3):event(e(a),2,3),
                    (back&2)==0?event(e(b),4):event(e(b),2,4),
                    event(e(c),5),event(e(13),6),event(e(14),7),end(Exit.EXCEPTIONAL));
            Plan got=both(g,List.of((flags&1)!=0,(flags&2)!=0));
            cases++; if(got==null)rejected++;else admitted++;
        }
        accepted(chain(e(1),e(5),e(6),e(17),e(9),e(10),e(13)));
        denied(chain(e(1),e(5),e(7),e(9),e(11),e(13)));
        denied(chain(e(1),e(7),e(6),e(11),e(10),e(13)));
        denied(chain(e(1),e(7),e(3),e(11),e(13)));
        accepted(chain(e(1),e(7),e(18),e(11),e(13)));
        denied(chain(e(1),e(5),e(16),e(9),e(13)));
        denied(chain(e(1),e(5),e(13),e(9)));
        denied(chain(e(1),e(5),e(9),e(17),e(13)));
        accepted(chain(e(1),e(5),e(9),e(5),e(9),e(13)));
        accepted(List.of(event(e(1),1),event(e(5),2),event(e(9),3),
                event(e(13),0,4),end(Exit.NORMAL)));
        denied(List.of(event(e(1),1),event(e(5),2),
                event(e(13),0,3),end(Exit.NORMAL)));
        accepted(chain(e(1),e(16),e(13),e(1),e(13)));
        denied(chain(e(1),e(13),e(1),e(9),e(13)));
        accepted(chain(e(1),e(2),e(7),e(8),e(11),e(12),e(13),e(14)));
        require(cases==128000&&admitted>0&&rejected>0);
        System.out.printf("AGGREGATE_CFG_LIFETIME_V2_PASS cases=%d admitted=%d rejected=%d directed=14%n",
                cases,admitted,rejected);
    }
}
