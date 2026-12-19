package dev.oreslang.runtime;

// HOST_ONLY: serialized interleavings of two independent sealed pumps.
public final class OwnerComposedDrainParity {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static int rank(OwnerCompletionPump p){
        var s=p.resourceSnapshot();
        check(s.sealed()&&s.free()>=0&&s.reserved()>=0&&s.ready()>=0&&s.running()>=0&&s.running()<=1&&s.retired()>=0);
        check(s.capacity()==s.free()+s.reserved()+s.ready()+s.running()+s.retired());
        int r=3*s.reserved()+2*s.ready()+s.running();
        check(s.drained()==(r==0));return r;
    }
    public static void main(String[] args)throws Exception{
        int histories=0,steps=0;int[] claims={0};
        for(int roles=0;roles<2;roles++)for(int cancels=0;cancels<16;cancels++)for(int mask=0;mask<256;mask++){
            if(Integer.bitCount(mask)!=4)continue;
            var p=new OwnerCompletionPump[]{new OwnerCompletionPump(2),new OwnerCompletionPump(2)};
            var t=new OwnerCompletionPump.Ticket[2][2];
            for(int i=0;i<2;i++){for(int k=0;k<2;k++){t[i][k]=p[i].reserve();check(t[i][k]!=null);}p[i].seal();check(rank(p[i])==6);}
            int[] pos={0,0},delivered={0,0};
            for(int k=0;k<8;k++){
                final int i=((mask>>k)&1)^roles,j=1-i,op=pos[i]++;
                final int before=rank(p[i]),peer=rank(p[j]);
                check(p[i].reserve()==null&&!p[i].complete(t[j][0],999)&&!p[i].cancel(t[j][0]));
                check(rank(p[i])==before&&rank(p[j])==peer);
                if(op<2){
                    if(((cancels>>(2*i+op))&1)!=0){check(p[i].cancel(t[i][op]));check(rank(p[i])+3==before);}
                    else{check(p[i].complete(t[i][op],10*i+op));check(rank(p[i])+1==before);}
                }else{
                    int next=delivered[i];while(next<2&&((cancels>>(2*i+next))&1)!=0)next++;
                    final int expected=next;
                    var out=p[i].runOne(0,v->{check(expected<2&&v==10*i+expected);check(rank(p[i])+1==before&&rank(p[j])==peer);check(!p[i].sealedAndDrained());claims[0]++;delivered[i]=expected+1;});
                    if(expected==2)check(out==OwnerCompletionPump.Result.DRAINED&&before==0&&rank(p[i])==0);
                    else check(out==OwnerCompletionPump.Result.RAN&&rank(p[i])+2==before);
                }
                check(rank(p[j])==peer);steps++;
            }
            for(int i=0;i<2;i++){check(rank(p[i])==0&&p[i].sealedAndDrained());for(var ticket:t[i])check(!p[i].cancel(ticket)&&!p[i].complete(ticket,999));}
            histories++;
        }
        check(histories==2240&&steps==17920&&claims[0]==4480);
        System.out.println("OWNER_COMPOSED_DRAIN_PASS histories="+histories+" steps="+steps+" claims="+claims[0]+" guest=no");
    }
}
