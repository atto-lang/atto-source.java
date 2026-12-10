import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Independent finite lifetime model; not production compiler/runtime evidence. */
public final class VerifyErrorLifetimeReference {
    record Handle(int slot, int generation) {}
    record Cell(int generation, int refs, int message) {}
    record State(List<Handle> roots, List<Cell> cells) {}
    record Receipt(int states, int transitions, String violation) {}
    enum Defect { NONE, STALE_GENERATION, MESSAGE_IDENTITY, DUPLICATE_MOVE, OMIT_PIN, EARLY_FREE }
    static State initial() {
        return new State(Arrays.asList(new Handle[5]), List.of(new Cell(0,0,0),new Cell(0,0,0)));
    }
    static boolean valid(State s, Handle h, Defect d) {
        Cell c=s.cells().get(h.slot());
        return c.refs()>0 && (d==Defect.STALE_GENERATION || c.generation()==h.generation());
    }
    static String invariant(State s, Defect d) {
        for(int i=0;i<2;i++) {
            Cell c=s.cells().get(i); int refs=0;
            for(Handle h:s.roots()) if(h!=null && h.slot()==i) {
                if(h.generation()!=c.generation()) return "generation fence";
                refs++;
            }
            if(refs!=c.refs()) return "root/refcount conservation";
            for(int g=1;g<=2;g++) if(valid(s,new Handle(i,g),d)!=(refs>0 && g==c.generation())) return "generation fence";
        }
        for(Handle a:s.roots()) for(Handle b:s.roots()) if(a!=null && b!=null) {
            boolean observed=d==Defect.MESSAGE_IDENTITY ? s.cells().get(a.slot()).message()==s.cells().get(b.slot()).message() : a.equals(b);
            if(observed!=a.equals(b)) return "nominal identity";
        }
        return null;
    }
    static State change(State s, int src, int dst, Handle h, Cell c) {
        var roots=new ArrayList<>(s.roots()); var cells=new ArrayList<>(s.cells());
        if(src>=0) roots.set(src,null);
        if(dst>=0) roots.set(dst,h);
        if(c!=null) cells.set(h.slot(),c);
        return new State(roots,cells);
    }
    static List<State> successors(State s, Defect d) {
        var out=new ArrayList<State>();
        for(int dst=0;dst<2;dst++) if(s.roots().get(dst)==null) for(int i=0;i<2;i++) {
            Cell c=s.cells().get(i);
            if(c.refs()==0 && c.generation()<2) for(int m=0;m<2;m++) {
                Handle h=new Handle(i,c.generation()+1);
                out.add(change(s,-1,dst,h,new Cell(h.generation(),1,m)));
            }
        }
        for(int[] pair:new int[][]{{0,1},{1,0},{2,3},{3,2},{2,4},{4,2}}) {
            int src=pair[0], dst=pair[1]; Handle h=s.roots().get(src);
            if(h!=null && s.roots().get(dst)==null) out.add(change(s,d==Defect.DUPLICATE_MOVE?-1:src,dst,h,null));
        }
        for(int src=0;src<2;src++) {
            Handle h=s.roots().get(src);
            if(h!=null && s.roots().get(2)==null) {
                Cell c=s.cells().get(h.slot());
                out.add(change(s,-1,2,h,new Cell(c.generation(),c.refs()+(d==Defect.OMIT_PIN?0:1),c.message())));
            }
        }
        for(int src=0;src<5;src++) {
            Handle h=s.roots().get(src);
            if(h!=null) {
                Cell c=s.cells().get(h.slot());
                out.add(change(s,src,-1,h,new Cell(c.generation(),d==Defect.EARLY_FREE?0:c.refs()-1,c.message())));
            }
        }
        return out;
    }
    static Receipt explore(Defect d) {
        var queue=new ArrayDeque<State>(); var visited=new HashSet<State>();
        State initial=initial(); queue.add(initial); visited.add(initial); int edges=0;
        while(!queue.isEmpty()) {
            State s=queue.remove(); String failure=invariant(s,d);
            if(failure!=null) return new Receipt(visited.size(),edges,failure);
            for(State next:successors(s,d)) { edges++; if(visited.add(next)) queue.add(next); }
        }
        return new Receipt(visited.size(),edges,null);
    }
    public static void main(String[] args) {
        Receipt baseline=explore(Defect.NONE);
        if(baseline.violation()!=null || baseline.states()!=3217 || baseline.transitions()!=17432) throw new AssertionError(baseline);
        int detected=0;
        for(Defect defect:Defect.values()) if(defect!=Defect.NONE) {
            Receipt r=explore(defect);
            if(r.violation()==null) throw new AssertionError(defect);
            System.out.println(defect+": "+r.violation()); detected++;
        }
        System.out.printf("PASS %d states, %d transitions, %d mutation controls; REFERENCE_ONLY%n",baseline.states(),baseline.transitions(),detected);
    }
}
