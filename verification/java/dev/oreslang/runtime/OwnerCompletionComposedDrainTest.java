package dev.oreslang.runtime;

// Same sealed-pump histories as native Forge/LLVM and managed .NET.
public final class OwnerCompletionComposedDrainTest {
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("composed drain");
    }
    private static int rank(OwnerCompletionPump p) {
        var s=p.resourceSnapshot();
        check(s.sealed()&&s.capacity()==s.free()+s.reserved()+s.ready()+s.running()+s.retired()&&s.running()<=1);
        int rank=3*s.reserved()+2*s.ready()+s.running();
        check(s.drained()==(rank==0));
        return rank;
    }
    public static void main(String[] args) throws InterruptedException {
        int histories=0,steps=0;
        int[] claims={0};
        for(int roles=0;roles<2;roles++)
        for(int cancels=0;cancels<16;cancels++)
        for(int mask=0;mask<256;mask++){
            if(Integer.bitCount(mask)!=4)continue;
            OwnerCompletionPump[] p={new OwnerCompletionPump(2),new OwnerCompletionPump(2)};
            OwnerCompletionPump.Ticket[][] t=new OwnerCompletionPump.Ticket[2][2];
            for(int i=0;i<2;i++){
                for(int j=0;j<2;j++){t[i][j]=p[i].reserve();check(t[i][j]!=null);}
                p[i].seal();check(rank(p[i])==6);
            }
            int[] pos={0,0},delivered={0,0};
            for(int k=0;k<8;k++){
                int i=((mask>>k)&1)^roles,j=1-i,op=pos[i]++;
                int before=rank(p[i]),peer=rank(p[j]);
                check(p[i].reserve()==null);
                check(!p[i].complete(t[j][0],999)&&!p[i].cancel(t[j][0]));
                check(rank(p[i])==before&&rank(p[j])==peer);
                if(op<2){
                    boolean cancel=((cancels>>(2*i+op))&1)!=0;
                    if(cancel){check(p[i].cancel(t[i][op]));check(rank(p[i])+3==before);}
                    else{check(p[i].complete(t[i][op],10L*i+op));check(rank(p[i])+1==before);}
                }else{
                    int expected=delivered[i];
                    while(expected<2&&((cancels>>(2*i+expected))&1)!=0)expected++;
                    final int next=expected;
                    var out=p[i].runOne(0,v->{
                        check(next<2&&v==10L*i+next);
                        check(rank(p[i])+1==before&&rank(p[j])==peer&&!p[i].sealedAndDrained());
                        claims[0]++;delivered[i]=next+1;
                    });
                    if(next==2)check(out==OwnerCompletionPump.Result.DRAINED&&rank(p[i])==before&&before==0);
                    else check(out==OwnerCompletionPump.Result.RAN&&rank(p[i])+2==before);
                }
                check(rank(p[j])==peer);steps++;
            }
            for(int i=0;i<2;i++){
                check(rank(p[i])==0&&p[i].sealedAndDrained());
                for(int j=0;j<2;j++)check(!p[i].cancel(t[i][j])&&!p[i].complete(t[i][j],999));
            }
            histories++;
        }
        check(histories==2240&&steps==17920&&claims[0]==4480);
        System.out.println("JAVA_COMPOSED_DRAIN_PASS histories="+histories+" steps="+steps+" claims="+claims[0]+" guest=no");
    }
}
