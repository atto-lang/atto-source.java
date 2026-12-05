import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// Standalone weighted checkpoint reference; not integrated into guest lowering.
public final class WeightedCheckpointCertificateV1 {
    private record Block(long cost, boolean cut, int[] next) {}
    private static long[] certificate(List<Block> blocks, long budget) {
        int n = blocks.size();
        if (n == 0 || n > 4096 || budget < 1) return null;
        int[] indegree = new int[n], ready = new int[n];
        long[] rank = new long[n];
        int edges = 0, count = 0;
        for (Block b : blocks) {
            if (b.cost < 1 || b.cost > budget) return null;
            for (int w : b.next) {
                if (w < 0 || w >= n || ++edges > 65536) return null;
                if (!b.cut) indegree[w]++;
            }
        }
        for (int v=0; v<n; v++) if (indegree[v]==0) ready[count++]=v;
        for (int i=0; i<count; i++) {
            int v=ready[i]; Block b=blocks.get(v);
            if (b.cost > budget-rank[v]) return null;
            long end=rank[v]+b.cost;
            if (!b.cut) for(int w:b.next) {
                rank[w]=Math.max(rank[w],end);
                if (--indegree[w]==0) ready[count++]=w;
            }
        }
        return count==n ? rank : null;
    }
    private static boolean visit(List<Block> blocks,long budget,int v,long spent,int seen) {
        if ((seen&(1<<v))!=0) return false;
        Block b=blocks.get(v); long end=spent+b.cost;
        if (end>budget) return false;
        if (b.cut) return true;
        for(int w:b.next) if(!visit(blocks,budget,w,end,seen|(1<<v))) return false;
        return true;
    }
    private static boolean oracle(List<Block> blocks,long budget) {
        for(int v=0;v<blocks.size();v++) if(!visit(blocks,budget,v,0,0)) return false;
        return true;
    }
    private static Block b(long cost,boolean cut,int... next) { return new Block(cost,cut,next); }
    private static void require(boolean ok) { if(!ok) throw new AssertionError("weighted certificate mismatch"); }
    public static void main(String[] args) {
        int cases=0, accepted=0;
        for(int g=0;g<512;g++) for(int cut=0;cut<8;cut++) for(int cost=0;cost<8;cost++) {
            List<Block> blocks=new ArrayList<>();
            for(int v=0;v<3;v++) {
                int[] next=new int[3]; int count=0;
                for(int w=0;w<3;w++) if((g&(1<<(3*v+w)))!=0) next[count++]=w;
                blocks.add(b(1+((cost>>v)&1),(cut&(1<<v))!=0,Arrays.copyOf(next,count)));
            }
            for(long budget=1;budget<=6;budget++) {
                long[] rank=certificate(blocks,budget);
                require((rank!=null)==oracle(blocks,budget));
                if(rank!=null) {
                    accepted++;
                    for(int v=0;v<blocks.size();v++) {
                        Block x=blocks.get(v);
                        require(rank[v]+x.cost<=budget);
                        if(!x.cut) for(int w:x.next) require(rank[w]>=rank[v]+x.cost);
                    }
                }
                cases++;
            }
        }
        require(cases==196608);
        require(certificate(List.of(b(1,false,0)),6)==null);
        require(Arrays.equals(certificate(List.of(b(1,true,0)),1),new long[]{0}));
        require(certificate(List.of(b(2,false,1),b(2,true)),3)==null);
        require(Arrays.equals(certificate(List.of(b(2,false,1,1),b(2,true)),4),new long[]{0,2}));
        require(certificate(List.of(b(1,true,1)),3)==null);
        require(certificate(List.of(b(0,true)),3)==null);
        require(certificate(List.of(b(1,false)),0)==null);
        require(certificate(List.of(b(1,false,1),b(1,false,1)),6)==null);
        require(certificate(List.of(b(Long.MAX_VALUE,false,1),b(1,true)),Long.MAX_VALUE)==null);
        System.out.printf("WEIGHTED_CERTIFICATE_PASS cases=%d accepted=%d rejected=%d controls=9%n",cases,accepted,cases-accepted);
    }
}
