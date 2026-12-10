// Independent logical oracle: recompute every ancestor from live owners, not path deltas.
// Small bounded integer corpus only; no production Java runtime or physical ownership claim.
public final class CbcTreeParityV1 {
    private static final int[] PARENT={0,0,0,1,2,4}, NODES={0,3,5};
    private static final int[][] CAP={{3,3},{2,2},{3,3},{2,2},{2,3},{3,3}}, Q={{2,1},{1,2}};
    private static int[][] charges(int[] owners){
        int[][] used=new int[PARENT.length][2];
        for(int i=0;i<owners.length;i++)if(owners[i]>=0){
            int n=owners[i];for(;;){for(int p=0;p<2;p++)used[n][p]+=Q[i][p];if(n==0)break;n=PARENT[n];}
        }
        return used;
    }
    private static boolean fits(int[][] used){for(int n=0;n<used.length;n++)for(int p=0;p<2;p++)if(used[n][p]>CAP[n][p])return false;return true;}
    public static void main(String[] args){
        int radix=18,histories=radix*radix*radix*radix,accepted=0,denied=0;
        StringBuilder row=new StringBuilder(160);
        for(int h=0;h<histories;h++){
            int[] owners={-1,-1};boolean[] stale={false,false};int code=h;row.setLength(0);row.append(h);
            for(int step=0;step<4;step++){
                int a=code%radix;code/=radix;int owner=a%2,op=a/2;
                int[] proposed=owners.clone();boolean ok=false;
                if(op<3&&owners[owner]<0){proposed[owner]=NODES[op];ok=fits(charges(proposed));}
                else if(op>=3&&op<6&&owners[owner]>=0&&owners[owner]!=NODES[op-3]){proposed[owner]=NODES[op-3];ok=fits(charges(proposed));if(ok)stale[owner]=true;}
                else if(op==6&&owners[owner]>=0){proposed[owner]=-1;ok=true;stale[owner]=true;}
                else if(op>=7&&stale[owner]){ok=false;} // stale receipt cannot alter current ownership
                if(ok){owners=proposed;accepted++;}else denied++;
                row.append('\t').append(ok?1:0);for(int[] v:charges(owners))row.append(',').append(v[0]).append(',').append(v[1]);
            }
            System.out.println(row);
        }
        System.err.printf("CBC_TREE_PARITY_PASS histories=%d operations=%d accepted=%d denied=%d%n",histories,histories*4,accepted,denied);
    }
}
