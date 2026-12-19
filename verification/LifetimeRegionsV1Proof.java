import dev.atto.compiler.lifetime.LifetimeRegionsV1;
import java.util.ArrayList;
import java.util.Arrays;

public final class LifetimeRegionsV1Proof {
    private static boolean sub(long a,long b) { return (a & b) == a; }
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int[][] pairs={{0,1},{0,2},{1,0},{1,2},{2,0},{2,1}};
        long[][] masks=new long[64][3];
        for(int i=0;i<64;i++) for(int j=0;j<3;j++) masks[i][j]=(i>>(2*j))&3;
        long cases=0,feasible=0,rejected=0,assignments=0;
        for(int g=0;g<64;g++) {
            var es=new ArrayList<int[]>();
            for(int i=0;i<6;i++) if((g&(1<<i))!=0) es.add(pairs[i]);
            int[][] edges=es.toArray(int[][]::new);
            var candidates=new ArrayList<long[]>();
            for(long[] a:masks) {
                boolean valid=true; for(int[] e:edges) valid &= sub(a[e[1]],a[e[0]]);
                if(valid) candidates.add(a);
            }
            for(long[] r:masks) for(long[] u:masks) {
                long[] least=null;
                for(long[] a:candidates) {
                    assignments++; boolean valid=true;
                    for(int i=0;i<3;i++) valid &= sub(r[i],a[i]) && sub(a[i],u[i]);
                    if(valid) { if(least==null) least=a.clone(); else for(int i=0;i<3;i++) least[i]&=a[i]; }
                }
                var result=LifetimeRegionsV1.solve(2,r,u,edges);
                require(Arrays.equals(result.orElse(null),least));
                cases++; if(result.isPresent()) feasible++; else rejected++;
            }
        }
        long[] r=new long[64],u=new long[64]; Arrays.fill(u,-1L); r[63]=Long.MIN_VALUE;
        int[][] chain=new int[64][2]; for(int i=0;i<63;i++) chain[i]=new int[]{i,i+1}; chain[63]=new int[]{63,0};
        for(long x:LifetimeRegionsV1.solve(64,r,u,chain).orElseThrow()) require(x==Long.MIN_VALUE);
        require(r[0]==0); u[0]=0; require(LifetimeRegionsV1.solve(64,r,u,chain).isEmpty());
        int malformed=0;
        try { LifetimeRegionsV1.solve(65,r,u,chain); } catch(IllegalArgumentException e) { malformed++; }
        try { LifetimeRegionsV1.solve(1,new long[]{2},new long[]{3},new int[0][2]); } catch(IllegalArgumentException e) { malformed++; }
        try { LifetimeRegionsV1.solve(1,new long[]{1},new long[]{0},new int[][]{{0,1}}); } catch(IllegalArgumentException e) { malformed++; }
        require(malformed==3 && cases==262144 && feasible==23094 && rejected==239050 && assignments==3702784);
        System.out.println("cases="+cases+" feasible="+feasible+" rejected="+rejected+" assignments="+assignments+" malformed="+malformed);
    }
}
