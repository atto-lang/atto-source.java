import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class MobileCapabilityGateTest {
    record Entry(long id,int cap){}
    static void check(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args){
        MobileCapabilityGate g=new MobileCapabilityGate();long owner=0,steps=0;
        long[] out=new long[257];
        for(int capacity=1;capacity<=3;capacity++)for(int trace=0;trace<32768;trace++){
            owner++;check(g.open(0,owner,capacity,5)==1);int phase=0,grants=5,x=trace;long next=0,first=-1;
            List<Entry> q=new ArrayList<>();
            for(int i=0;i<5;i++){
                int e=x%8;x/=8;Arrays.fill(out,-99);
                if(e<2){int cap=e*2;boolean admit=phase==0&&(grants&(1<<cap))!=0&&q.size()<capacity;
                    check(g.issue(0,owner,cap,out)==(admit?1:0));
                    if(admit){check(out[0]==next);if(first<0)first=next;q.add(new Entry(next++,cap));}else check(out[0]==-99);
                }else if(e==2){boolean found=false;for(int j=0;j<q.size();j++)if(q.get(j).id()==first){q.remove(j);found=true;break;}
                    check(g.finish(0,owner,first)==(found?1:0));
                }else if(e==3){grants&=~4;List<Entry> removed=q.stream().filter(t->t.cap()==2).toList();q.removeIf(t->t.cap()==2);
                    check(g.revoke(0,owner,2,out)==1);check(out[0]==removed.size());for(int j=0;j<removed.size();j++)check(out[j+1]==removed.get(j).id());
                }else{int target=e-4;if(phase==3&&target!=3){check(g.transition(0,owner,target,out)==0);check(out[0]==-99);}
                    else{phase=target;check(g.transition(0,owner,target,out)==1);check(out[0]==(phase==0?0:q.size()));if(phase!=0){for(int j=0;j<q.size();j++)check(out[j+1]==q.get(j).id());q.clear();}}
                }
                check(g.issue(0,owner,3,out)==0);steps++;
            }
            check(g.transition(0,owner,3,out)==1);check(out[0]==q.size());for(int j=0;j<q.size();j++)check(out[j+1]==q.get(j).id());check(g.releaseQuiesced(0,owner)==1);
        }
        long a=owner+1,b=owner+2;check(g.open(0,a,1,1)==1);check(g.open(1,b,1,1)==1);
        check(g.issue(0,a,0,out)==1);check(g.issue(1,b,0,out)==1);check(g.finish(0,b,0)==0);check(g.transition(0,b,3,out)==0);check(g.revoke(0,b,0,out)==0);
        check(g.open(0,b+1,1,1)==0);check(g.releaseQuiesced(0,a)==0);check(g.transition(0,a,3,out)==1);check(g.releaseQuiesced(0,a)==1);
        check(g.open(0,a,1,1)==0);check(g.open(0,b+1,1,1)==1);check(g.issue(0,b+1,0,out)==1);check(g.finish(0,a,0)==0);check(g.finish(0,b+1,0)==1);check(g.finish(0,b+1,0)==0);
        check(g.transition(0,b+1,3,new long[1])==-1);check(g.revoke(0,b+1,0,new long[1])==-1);
        // Full unsigned owner range, cancellation capacity, and short-buffer atomicity.
        MobileCapabilityGate edge=new MobileCapabilityGate();long hi=Long.MAX_VALUE,top=-1L;
        check(edge.open(0,hi,256,1)==1);for(int i=0;i<256;i++){check(edge.issue(0,hi,0,out)==1);check(out[0]==i);}
        check(edge.issue(0,hi,0,out)==0);check(edge.transition(0,hi,3,new long[256])==-1);check(edge.revoke(0,hi,0,new long[256])==-1);
        check(edge.transition(0,hi,3,out)==1&&out[0]==256);for(int i=0;i<256;i++)check(out[i+1]==i);
        check(edge.releaseQuiesced(0,hi)==1);check(edge.open(0,Long.MIN_VALUE,1,1)==1);check(edge.open(1,hi,1,1)==0);
        check(edge.transition(0,Long.MIN_VALUE,3,out)==1);check(edge.releaseQuiesced(0,Long.MIN_VALUE)==1);
        check(edge.open(0,top,1,1)==1);check(edge.transition(0,top,3,out)==1);check(edge.releaseQuiesced(0,top)==1);
        check(edge.open(0,0,1,1)==-1);check(edge.open(0,Long.MIN_VALUE,1,1)==0);check(edge.open(0,top,1,1)==0);
        System.out.println("MOBILE_JAVA_GATE_PASS "+owner+" "+steps);
    }
}
