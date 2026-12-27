package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Shared three-name inventory census; actual typed compiler, not guest/AOT execution. */
final class IncrementalInventoryCensusTest {
    private static final String[] NAMES = {"a", "b", "c"};
    private static final int[][] EDGES = {{0,1},{0,2},{1,0},{1,2},{2,0},{2,1}};
    private static final int[][] RANKS = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
    private static final String SENTINEL = "src/sentinel.atto";
    private static final PackageLayout LAYOUT = new PackageLayout(Map.of("src","inventory"));
    private record Graph(int present, int edges) {}
    private static boolean has(int mask, int i) { return (mask & (1 << i)) != 0; }
    private static String path(int i) { return "src/" + NAMES[i] + ".atto"; }

    private static ArrayList<Graph> inventories() {
        var out = new ArrayList<Graph>();
        for (int p=0;p<8;p++) for (int g=0;g<64;g++) {
            boolean valid=true;
            for(int k=0;k<6;k++) if(has(g,k) &&
                (!has(p,EDGES[k][0]) || !has(p,EDGES[k][1]))) valid=false;
            if(!valid) continue;
            for(var rank:RANKS) {
                boolean ordered=true;
                for(int k=0;k<6;k++) if(has(g,k) &&
                    rank[EDGES[k][0]]>=rank[EDGES[k][1]]) ordered=false;
                if(ordered) { out.add(new Graph(p,g)); break; }
            }
        }
        return out;
    }

    private static Set<String> deps(Graph g,int i) {
        var out=new LinkedHashSet<String>();
        for(int k=0;k<6;k++) if(has(g.edges,k)&&EDGES[k][0]==i) out.add(path(EDGES[k][1]));
        return out;
    }
    private static Map<String,String> sources(Graph g) {
        var out=new LinkedHashMap<String,String>();
        out.put(SENTINEL,"pub fnc sentinel(): bool { return true; }");
        for(int i=0;i<3;i++) {
            if(!has(g.present,i)) continue;
            var s=new StringBuilder();
            String value="true";
            for(int k=0;k<6;k++) if(has(g.edges,k)&&EDGES[k][0]==i) {
                String child=NAMES[EDGES[k][1]];
                s.append("import fnc {").append(child).append("} from \"./")
                    .append(child).append(".atto\"; ");
                value=child+"()";
            }
            s.append("pub fnc ").append(NAMES[i]).append("(): bool { return ")
                .append(value).append("; }");
            out.put(path(i),s.toString());
        }
        return out;
    }

    private static IncrementalCompiler.BuildResult build(IncrementalCompiler c,boolean strict,
            Map<String,String> source) {
        return strict ? c.compileStrictAtto(source,Map.of(),LAYOUT)
                      : c.compile(source,Map.of(),LAYOUT);
    }

    private static void compare(IncrementalCompiler.BuildResult warm,
            IncrementalCompiler.BuildResult cold, Graph graph) {
        assertEquals(cold.units(),warm.units());
        assertEquals(cold.structuredNamespaceInterfaces(),warm.structuredNamespaceInterfaces());
        assertEquals(cold.packageInterfaces(),warm.packageInterfaces());
        assertEquals(cold.initializationGroups(),warm.initializationGroups());
        assertEquals(sources(graph).keySet(),warm.units().keySet());
        assertEquals(Set.of(),warm.units().get(SENTINEL).dependencies());
        for(int i=0;i<3;i++) if(has(graph.present,i))
            assertEquals(deps(graph,i),warm.units().get(path(i)).dependencies());
    }

    @Test void sharedInventoryTransitionsMatchColdCompilerAndRollback() {
        var graphs=inventories();
        assertEquals(38,graphs.size());
        int total=0;
        for(boolean strict:new boolean[]{false,true}) {
            int transitions=0;
            for(var old:graphs) for(var next:graphs) {
                int edited=old.present^next.present;
                if(Integer.bitCount(edited)!=1) continue;
                int common=old.present&next.present;
                boolean same=true;
                for(int k=0;k<6;k++) if(has(common,EDGES[k][0]) &&
                        has(common,EDGES[k][1]) && has(old.edges^next.edges,k)) same=false;
                if(!same) continue;
                transitions++;
                var c=new IncrementalCompiler();
                var before=sources(old); var after=sources(next);
                var baseline=build(c,strict,before);
                compare(baseline,build(new IncrementalCompiler(),strict,before),old);
                var warm=build(c,strict,after);
                compare(warm,build(new IncrementalCompiler(),strict,after),next);
                // Independent reverse reachability on the union, seeded with changed
                // membership and surviving source text edits.
                int dirty=edited;
                for(int i=0;i<3;i++) if(has(common,i) &&
                        !before.get(path(i)).equals(after.get(path(i)))) dirty|=1<<i;
                int prev;
                do {
                    prev=dirty;
                    for(int k=0;k<6;k++) if(has(old.edges|next.edges,k) &&
                            has(prev,EDGES[k][1])) dirty|=1<<EDGES[k][0];
                } while(prev!=dirty);
                assertSame(baseline.units().get(SENTINEL),warm.units().get(SENTINEL));
                for(int i=0;i<3;i++) if(has(common,i)&&!has(dirty,i))
                    assertSame(baseline.units().get(path(i)),warm.units().get(path(i)));
                var invalid=new LinkedHashMap<>(after);
                invalid.put(SENTINEL,"import fnc {absent} from \"./absent.atto\"; "
                        +"pub fnc sentinel(): bool { return absent(); }");
                assertThrows(IllegalArgumentException.class,()->build(c,strict,invalid));
                var retry=build(c,strict,after);
                assertEquals(after.keySet(),retry.reusedUnits());
                assertTrue(retry.rebuiltUnits().isEmpty());
                assertTrue(retry.reparsedUnits().isEmpty());
                for(String id:after.keySet()) assertSame(warm.units().get(id),retry.units().get(id));
                compare(build(c,strict,before),baseline,old);
            }
            assertEquals(192,transitions);
            total+=transitions;
        }
        assertEquals(384,total);
        System.out.println("JAVA_INVENTORY_PASS transitions="+total+" rollback="+total);
    }
}
