package dev.oreslang.runtime;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;

public final class OwnerCompletionDifferentialTest {
    static final class Slot {
        int phase,id=-1,stamp;
        long generation,value;
        Slot(int stamp,long seed){this.stamp=stamp;generation=seed;}
    }
    static final class Rng {
        int x;
        Rng(int x){this.x=x;}
        int next(){x^=x<<13;x^=x>>>17;x^=x<<5;return x;}
        int mod(int n){return Integer.remainderUnsigned(next(),n);}
        long value(){return (Integer.toUnsignedLong(next())<<32)|Integer.toUnsignedLong(next());}
    }
    static long mix(long d,long v){for(int i=0;i<8;i++){d^=(v>>>(i*8))&255L;d*=1099511628211L;}return d;}
    static void check(boolean ok){if(!ok)throw new AssertionError("differential");}
    static void guard(OwnerCompletionPump p, boolean expected){check(p.canDispatchHere()==expected);}
    static void no(long v){throw new AssertionError("unexpected callback");}
    public static void main(String[] args)throws Exception {
        int decisions=0;
        long digest=0xcbf29ce484222325L;
        for(int cap:new int[]{1,2,4,8})for(long seed:new long[]{0,Long.MAX_VALUE-1,-4,-1})for(int trial=0;trial<8;trial++){
            var p=OwnerCompletionPump.withSeed(cap,seed);guard(p,true);
            var foreign=new AtomicBoolean(true);
            var thread=new Thread(()->foreign.set(p.canDispatchHere()));thread.start();thread.join();check(!foreign.get());
            var slots=new Slot[cap];for(int i=0;i<cap;i++)slots[i]=new Slot(cap-i,seed);
            var ready=new ArrayDeque<Integer>();var tickets=new ArrayList<OwnerCompletionPump.Ticket>();
            var rng=new Rng(0x9e3779b9^cap^(trial*0x45d9f3b));
            int stamp=cap;boolean sealed=false;
            for(int step=0;step<512;step++){
                if(step==480){p.seal();sealed=true;}
                int op=rng.mod(7),id=tickets.isEmpty()?0:rng.mod(tickets.size());long value=rng.value();
                digest=mix(mix(mix(digest,op),id),value);
                if(op<2){
                    Slot chosen=null;
                    if(!sealed)for(var s:slots)if(s.phase==0&&s.generation!=-1&&(chosen==null||s.stamp>chosen.stamp))chosen=s;
                    var actual=p.reserve();check((actual!=null)==(chosen!=null));digest=mix(digest,actual!=null?1:0);
                    if(chosen!=null){chosen.phase=1;chosen.generation++;chosen.id=tickets.size();}
                    tickets.add(actual);
                }else if(op==2||op==3){
                    int chosen=-1;for(int i=0;i<cap;i++)if(slots[i].phase==1&&slots[i].id==id)chosen=i;
                    var t=id<tickets.size()?tickets.get(id):null;
                    boolean actual=op==2?p.complete(t,value):p.cancel(t);check(actual==(chosen>=0));digest=mix(digest,actual?1:0);
                    if(chosen>=0){var s=slots[chosen];if(op==2){s.phase=2;s.value=value;ready.add(chosen);}else{s.phase=0;s.stamp=++stamp;}}
                }else{
                    Integer i=ready.poll();boolean drained=sealed;for(var s:slots)drained&=s.phase==0;
                    var expected=i!=null?OwnerCompletionPump.Result.RAN:drained?OwnerCompletionPump.Result.DRAINED:OwnerCompletionPump.Result.TIMEOUT;
                    long[] delivered={0,0};
                    var actual=p.runOne(0,v->{delivered[0]=v;delivered[1]++;check(i!=null&&slots[i].value==v);guard(p,false);
                        try{check(p.runOne(0,OwnerCompletionDifferentialTest::no)==OwnerCompletionPump.Result.BUSY);}catch(InterruptedException ex){throw new AssertionError(ex);}
                    });
                    check(actual==expected&&delivered[1]==(i!=null?1:0));digest=mix(mix(digest,actual==OwnerCompletionPump.Result.RAN?1:actual==OwnerCompletionPump.Result.DRAINED?2:0),delivered[0]);if(i!=null){slots[i].phase=0;slots[i].stamp=++stamp;}guard(p,true);
                }
                decisions++;
            }
            p.seal();
            for(int id=0;id<tickets.size();id++){
                Slot chosen=null;for(var s:slots)if(s.phase==1&&s.id==id)chosen=s;
                check(p.cancel(tickets.get(id))==(chosen!=null));if(chosen!=null)chosen.phase=0;
            }
            while(!ready.isEmpty()){var s=slots[ready.remove()];check(p.runOne(0,v->check(v==s.value))==OwnerCompletionPump.Result.RAN);s.phase=0;}
            check(p.runOne(0,OwnerCompletionDifferentialTest::no)==OwnerCompletionPump.Result.DRAINED);guard(p,true);
        }
        var p=new OwnerCompletionPump(1);check(p.complete(p.reserve(),1));
        try{p.runOne(0,v->{guard(p,false);throw new IllegalStateException("callback");});throw new AssertionError();}
        catch(IllegalStateException e){check(e.getMessage().equals("callback"));}
        guard(p,true);check(decisions==65536);
        check(digest==0x58e4eb32c7fc0937L);
        System.out.println("JAVA_OWNER_DIFFERENTIAL_PASS decisions=65536 scenarios=128");
        System.out.printf("ATTO_OWNER_TRACE_V1_PASS decisions=65536 digest=%016x%n",digest);
    }
}
