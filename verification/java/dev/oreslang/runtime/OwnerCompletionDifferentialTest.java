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
    static void check(boolean ok){if(!ok)throw new AssertionError("differential");}
    static void guard(OwnerCompletionPump p, boolean expected){check(p.canDispatchHere()==expected);}
    static void no(long v){throw new AssertionError("unexpected callback");}
    public static void main(String[] args)throws Exception {
        int decisions=0;
        for(int cap:new int[]{1,2,4,8})for(long seed:new long[]{0,Long.MAX_VALUE-1,-4,-1})for(int trial=0;trial<8;trial++){
            var p=new OwnerCompletionPump(cap,seed);guard(p,true);
            var foreign=new AtomicBoolean(true);
            var thread=new Thread(()->foreign.set(p.canDispatchHere()));thread.start();thread.join();check(!foreign.get());
            var slots=new Slot[cap];for(int i=0;i<cap;i++)slots[i]=new Slot(cap-i,seed);
            var ready=new ArrayDeque<Integer>();var tickets=new ArrayList<OwnerCompletionPump.Ticket>();
            var rng=new Rng(0x9e3779b9^cap^(trial*0x45d9f3b));
            int stamp=cap;boolean sealed=false;
            for(int step=0;step<512;step++){
                if(step==480){p.seal();sealed=true;}
                int op=rng.mod(7),id=tickets.isEmpty()?0:rng.mod(tickets.size());long value=rng.value();
                if(op<2){
                    Slot chosen=null;
                    if(!sealed)for(var s:slots)if(s.phase==0&&s.generation!=-1&&(chosen==null||s.stamp>chosen.stamp))chosen=s;
                    var actual=p.reserve();check((actual!=null)==(chosen!=null));
                    if(chosen!=null){chosen.phase=1;chosen.generation++;chosen.id=tickets.size();}
                    tickets.add(actual);
                }else if(op==2||op==3){
                    int chosen=-1;for(int i=0;i<cap;i++)if(slots[i].phase==1&&slots[i].id==id)chosen=i;
                    var t=id<tickets.size()?tickets.get(id):null;
                    boolean actual=op==2?p.complete(t,value):p.cancel(t);check(actual==(chosen>=0));
                    if(chosen>=0){var s=slots[chosen];if(op==2){s.phase=2;s.value=value;ready.add(chosen);}else{s.phase=0;s.stamp=++stamp;}}
                }else{
                    Integer i=ready.poll();boolean drained=sealed;for(var s:slots)drained&=s.phase==0;
                    var expected=i!=null?OwnerCompletionPump.Result.RAN:drained?OwnerCompletionPump.Result.DRAINED:OwnerCompletionPump.Result.TIMEOUT;
                    var actual=p.runOne(0,v->{check(i!=null&&slots[i].value==v);guard(p,false);
                        try{check(p.runOne(0,OwnerCompletionDifferentialTest::no)==OwnerCompletionPump.Result.BUSY);}catch(InterruptedException ex){throw new AssertionError(ex);}
                    });
                    check(actual==expected);if(i!=null){slots[i].phase=0;slots[i].stamp=++stamp;}guard(p,true);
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
        System.out.println("JAVA_OWNER_DIFFERENTIAL_PASS decisions=65536 scenarios=128");
    }
}
