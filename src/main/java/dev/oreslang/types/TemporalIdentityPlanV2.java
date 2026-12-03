package dev.oreslang.types;

import java.util.Arrays;
import java.util.ArrayDeque;

// Compiler-host planning only. Typed producer must authenticate distinct affine
// identities, fixed type/range and complete effect/edge inventory. No guest
// authority or cleanup certification. STOP preserves admitted loans only.
public final class TemporalIdentityPlanV2 {
    private TemporalIdentityPlanV2() {}
    public enum Op { READ, WRITE, ACQUIRE_R, ACQUIRE_W, RELEASE, PURE, UNKNOWN, SUSPEND, STOP }
    public record Edge(int to, boolean exceptional) {}
    public record Node(Op op, int id, Edge[] edges) {}
    public record Decision(int facts, boolean omit) {} // -1 = unreachable
    private static boolean local(Op op) { return op.ordinal()<=Op.RELEASE.ordinal(); }
    private static int transfer(int facts, Node n) {
        if (n.op==Op.UNKNOWN || n.op==Op.SUSPEND) return 0;
        if (!local(n.op)) return facts;
        int shift=2*n.id, old=(facts>>>shift)&3;
        int next=switch(n.op) { case RELEASE -> 0; case ACQUIRE_R -> 1; case READ -> old|1; default -> 3; };
        return (facts&~(3<<shift))|(next<<shift);
    }
    private static IllegalArgumentException bad() { return new IllegalArgumentException("E_TEMPORAL_CFG_V2_INPUT"); }
    public static Decision[] plan(int count, Node[] nodes) {
        if (count<1||count>8||nodes==null||nodes.length<1||nodes.length>64) throw bad();
        int n=nodes.length;
        Node[] graph=new Node[n];
        for (int i=0;i<n;i++) {
            Node v=nodes[i];
            if (v==null||v.op==null||v.edges==null||v.edges.length>2*n||
                (local(v.op)?v.id<0||v.id>=count:v.id!=-1)) throw bad();
            Edge[] edges=v.edges.clone();
            boolean[] seen=new boolean[2*n];
            for (Edge e:edges) {
                if (e==null||e.to<0||e.to>=n) throw bad();
                int key=2*e.to+(e.exceptional?1:0);
                if (seen[key]) throw bad();
                seen[key]=true;
            }
            graph[i]=new Node(v.op,v.id,edges);
        }
        int[] facts=new int[n];Arrays.fill(facts,-1);facts[0]=0;
        boolean[] queued=new boolean[n];queued[0]=true;
        ArrayDeque<Integer> q=new ArrayDeque<>();q.add(0);
        int enqueues=1;
        while (!q.isEmpty()) {
            int p=q.remove();queued[p]=false;
            int normal=transfer(facts[p],graph[p]);
            for (Edge e:graph[p].edges) {
                int out=e.exceptional?0:normal,v=e.to,next=facts[v]<0?out:facts[v]&out;
                if (next!=facts[v]) {
                    facts[v]=next;
                    if (!queued[v]) {queued[v]=true;q.add(v);if(++enqueues>(2*count+1)*n+1)throw new IllegalStateException("E_TEMPORAL_CFG_V2_NONCONVERGENT");}
                }
            }
        }
        Decision[] result=new Decision[n];
        for (int i=0;i<n;i++) {
            Node v=graph[i];int need=v.op==Op.READ?1:v.op==Op.WRITE?2:0;
            result[i]=new Decision(facts[i],facts[i]>=0&&need!=0&&(facts[i]&(need<<(2*v.id)))!=0);
        }
        return result;
    }
}
