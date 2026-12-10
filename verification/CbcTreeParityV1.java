// Bounded host oracle, not production compiler or physical resource ownership.
import java.util.Arrays;

public final class CbcTreeParityV1 {
    private static final int[] PARENT={0,0,0,1,2,4}, NODES={0,3,5};
    private static final int[][] CAP={{3,3},{2,2},{3,3},{2,2},{2,3},{3,3}}, Q={{2,1},{1,2}};
    private record Slot(int node,long gen) {}
    private record Handle(int owner,long gen) {}
    private static void require(boolean ok){if(!ok)throw new AssertionError("CBC invariant");}
    private static int[][] charges(Slot[] slots){
        int[][] used=new int[PARENT.length][2];
        for(int i=0;i<slots.length;i++)if(slots[i].node()>=0){
            int n=slots[i].node();for(;;){for(int p=0;p<2;p++)used[n][p]=Math.addExact(used[n][p],Q[i][p]);if(n==0)break;n=PARENT[n];}
        }
        return used;
    }
    private static boolean fits(int[][] used){for(int n=0;n<used.length;n++)for(int p=0;p<2;p++)if(used[n][p]<0||used[n][p]>CAP[n][p])return false;return true;}
    private static boolean valid(Slot[] s,Handle h){return h!=null&&s[h.owner()].node()>=0&&s[h.owner()].gen()==h.gen();}
    private static Handle replace(Slot[] s,int o,int n){
        if(s[o].gen()==Long.MAX_VALUE)return null;
        long g=Math.addExact(s[o].gen(),1);
        if(n>=0&&g==Long.MAX_VALUE)return null;
        Slot[] candidate=s.clone();candidate[o]=new Slot(n,g);
        if(!fits(charges(candidate)))return null;
        s[o]=candidate[o];return new Handle(o,g);
    }
    private static Handle reserve(Slot[] s,int o,int n){return s[o].node()<0?replace(s,o,n):null;}
    private static Handle transfer(Slot[] s,Handle h,int n){return valid(s,h)&&s[h.owner()].node()!=n?replace(s,h.owner(),n):null;}
    private static boolean retire(Slot[] s,Handle h){return valid(s,h)&&replace(s,h.owner(),-1)!=null;}
    private static void boundary(){
        Slot[] s={new Slot(-1,Long.MAX_VALUE-1),new Slot(-1,0)};
        Slot[] before=s.clone();require(reserve(s,0,0)==null&&Arrays.equals(s,before));
        s[0]=new Slot(-1,Long.MAX_VALUE-2);Handle h=reserve(s,0,0);
        require(h!=null&&h.gen()==Long.MAX_VALUE-1);before=s.clone();
        require(transfer(s,h,3)==null&&Arrays.equals(s,before));
        require(retire(s,h)&&s[0].equals(new Slot(-1,Long.MAX_VALUE)));
        require(Arrays.deepEquals(charges(s),new int[6][2]));before=s.clone();
        require(!retire(s,h)&&transfer(s,h,3)==null&&reserve(s,0,0)==null&&Arrays.equals(s,before));
        Handle other=reserve(s,1,5);require(other!=null&&retire(s,other)&&s[0].equals(before[0]));
        require(Arrays.deepEquals(charges(s),new int[6][2]));
    }
    public static void main(String[] args){
        boolean full=args.length==1&&args[0].equals("--full-state");
        require(args.length==0||full);boundary();
        int radix=18,histories=radix*radix*radix*radix,accepted=0,denied=0,stale=0;
        StringBuilder row=new StringBuilder(256);
        for(int h=0;h<histories;h++){
            Slot[] s={new Slot(-1,0),new Slot(-1,0)};Handle[] live=new Handle[2],old=new Handle[2];
            int code=h;row.setLength(0);row.append(h);
            for(int step=0;step<4;step++){
                int a=code%radix;code/=radix;int o=a%2,op=a/2;
                Slot[] before=s.clone();Handle[] beforeLive=live.clone(),beforeOld=old.clone();boolean ok=false;
                if(op<3&&live[o]==null){live[o]=reserve(s,o,NODES[op]);ok=live[o]!=null;}
                else if(op>=3&&op<6&&live[o]!=null){Handle r=transfer(s,live[o],NODES[op-3]);if(r!=null){old[o]=live[o];live[o]=r;ok=true;}}
                else if(op==6&&live[o]!=null){require(retire(s,live[o]));old[o]=live[o];live[o]=null;ok=true;}
                else if(op==7&&old[o]!=null){stale++;require(!retire(s,old[o]));}
                else if(op==8&&old[o]!=null){stale++;require(transfer(s,old[o],5)==null);}
                if(ok)accepted++;else{denied++;require(Arrays.equals(s,before)&&Arrays.equals(live,beforeLive)&&Arrays.equals(old,beforeOld));}
                row.append('\t').append(ok?1:0);for(int[] v:charges(s))row.append(',').append(v[0]).append(',').append(v[1]);
                for(int i=0;i<2;i++){
                    require(live[i]==null?s[i].node()<0:live[i].owner()==i&&valid(s,live[i]));
                    require(old[i]==null||old[i].owner()==i&&!valid(s,old[i]));
                    if(full)row.append(',').append(s[i].node()).append(',').append(s[i].gen()).append(',').append(live[i]==null?-1:live[i].gen()).append(',').append(old[i]==null?-1:old[i].gen());
                }
            }
            System.out.println(row);for(Handle r:live)if(r!=null)require(retire(s,r));require(Arrays.deepEquals(charges(s),new int[6][2]));
        }
        require(accepted==133524&&denied==286380&&stale==2320);
        System.err.printf("CBC_TREE_PARITY_PASS histories=%d operations=%d accepted=%d denied=%d stale=%d%n",histories,histories*4,accepted,denied,stale);
    }
}
