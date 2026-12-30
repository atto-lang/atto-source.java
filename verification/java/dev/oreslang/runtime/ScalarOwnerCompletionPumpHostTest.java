package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

public final class ScalarOwnerCompletionPumpHostTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static FutureTask<Void> start(Runnable task){
        FutureTask<Void> f=new FutureTask<>(task,null);new Thread(f).start();return f;
    }
    public static void main(String[] args)throws Exception{
        long max=(1L<<28)-1;
        var last=ScalarOwnerCompletionPump.withSeed(1,max-1);
        long ticketAtLimit=last.reserve();
        check(((ticketAtLimit>>>16)&max)==max && last.cancel(ticketAtLimit));
        check(last.reserve()==0 && !last.complete(ticketAtLimit,17));
        check(ScalarOwnerCompletionPump.withSeed(1,max).reserve()==0);
        for(long invalid:new long[]{-1,max+1,Long.MAX_VALUE}){
            try{ScalarOwnerCompletionPump.withSeed(1,invalid);throw new AssertionError();}
            catch(IllegalArgumentException expected){check("generation seed".equals(expected.getMessage()));}
        }
        var p=new ScalarOwnerCompletionPump(1);var q=new ScalarOwnerCompletionPump(1);
        var a=p.reserve();check(a!=0&&p.reserve()==0);check(!q.complete(a,1)&&!q.cancel(a));check(p.cancel(a));
        var b=p.reserve();check(b!=0&&!p.complete(a,1)&&!p.cancel(a));check(p.complete(b,42));check(!p.complete(b,43)&&!p.cancel(b));
        var foreign=new FutureTask<>(()->p.runOne(0,v->{throw new AssertionError();}));new Thread(foreign).start();check(foreign.get()==ScalarOwnerCompletionPump.Result.FOREIGN);
        check(p.runOne(0,v->{check(v==42&&p.reserve()==0);try{check(p.runOne(0,w->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.BUSY);}catch(InterruptedException e){throw new AssertionError(e);}})==ScalarOwnerCompletionPump.Result.RAN);
        var c=p.reserve();check(c!=0&&p.complete(c,7));
        try{p.runOne(0,v->{throw new IllegalStateException("callback");});throw new AssertionError();}catch(IllegalStateException expected){check(expected.getMessage().equals("callback"));}
        var d=p.reserve();check(d!=0);p.seal();check(p.reserve()==0);check(p.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.TIMEOUT);
        check(p.complete(d,9));check(p.runOne(0,v->check(v==9))==ScalarOwnerCompletionPump.Result.RAN);check(p.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);
        var interrupt=new ScalarOwnerCompletionPump(1);Thread.currentThread().interrupt();
        try{interrupt.runOne(0,v->{throw new AssertionError();});throw new AssertionError();}catch(InterruptedException expected){check(!Thread.currentThread().isInterrupted());}
        var e=interrupt.reserve();check(e!=0);interrupt.seal();var canceller=start(()->check(interrupt.cancel(e)));check(interrupt.runOne(2000,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);canceller.get();
        for(int i=0;i<256;i++){
            var race=new ScalarOwnerCompletionPump(1);var t=race.reserve();check(t!=0);var wins=new AtomicInteger();
            var x=start(()->{if(race.complete(t,11))wins.incrementAndGet();});var y=start(()->{if(race.cancel(t))wins.incrementAndGet();});x.get();y.get();check(wins.get()==1);race.seal();
            var r=race.runOne(0,v->check(v==11));check(r==ScalarOwnerCompletionPump.Result.RAN||r==ScalarOwnerCompletionPump.Result.DRAINED);check(race.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);
        }
        var inbox=new ScalarOwnerCompletionPump(8);int producers=4,each=5000;List<FutureTask<Void>> jobs=new ArrayList<>();
        for(int i=0;i<producers;i++){final int id=i;jobs.add(start(()->{for(int n=1;n<=each;n++){for(;;){var t=inbox.reserve();if(t!=0){check(inbox.complete(t,((long)id<<32)|n));break;}Thread.yield();}}}));}
        int[] seen=new int[producers];for(int i=0;i<producers*each;i++)check(inbox.runOne(2000,v->{int id=(int)(v>>>32);check(id>=0&&id<producers&&(v&0xffffffffL)==++seen[id]);})==ScalarOwnerCompletionPump.Result.RAN);
        for(var job:jobs)job.get();for(int n:seen)check(n==each);inbox.seal();check(inbox.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);
        var exhausted=new ScalarOwnerCompletionPump(8,2);var first=new long[8];var second=new long[8];
        for(int i=0;i<8;i++){var t=exhausted.reserve();check(t!=0);first[i]=t;}check(exhausted.reserve()==0);
        for(var t:first)check(exhausted.cancel(t));
        for(int i=0;i<8;i++){var t=exhausted.reserve();check(t!=0);second[i]=t;}check(exhausted.reserve()==0);
        for(var t:first)check(!exhausted.cancel(t)&&!exhausted.complete(t,99));
        for(int i=0;i<8;i++){if(i%2==0)check(exhausted.cancel(second[i]));else check(exhausted.complete(second[i],i));}
        check(exhausted.reserve()==0);
        for(int i=1;i<8;i+=2){final int n=i;
            if(i==3){try{exhausted.runOne(0,v->{check(v==n);throw new IllegalStateException("exhaust");});throw new AssertionError();}catch(IllegalStateException expected){check(expected.getMessage().equals("exhaust"));}}
            else check(exhausted.runOne(0,v->check(v==n))==ScalarOwnerCompletionPump.Result.RAN);
            check(exhausted.reserve()==0);
        }
        for(var t:second)check(!exhausted.cancel(t)&&!exhausted.complete(t,99));
        exhausted.seal();check(exhausted.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);
        // A serial workload must cycle every reusable slot before reusing one.
        for(int capacity:new int[]{1,2,3,8,17,64,65536}){
            var balanced=new ScalarOwnerCompletionPump(capacity,3);
            for(int generation=1;generation<=3;generation++)for(int slot=0;slot<capacity;slot++){
                long ticket=balanced.reserve();check(ticket!=0);
                check((ticket&0xffffL)==slot&&((ticket>>>16)&0xfffffffL)==generation);
                check(balanced.cancel(ticket));
            }
            check(balanced.reserve()==0);balanced.seal();
            check(balanced.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);
        }
        var issuer=new AtomicInteger((1<<20)-2);
        check(ScalarOwnerCompletionPump.allocateDomain(issuer)==(1<<20)-2);
        check(ScalarOwnerCompletionPump.allocateDomain(issuer)==(1<<20)-1);
        for(int i=0;i<10000;i++){
            try{ScalarOwnerCompletionPump.allocateDomain(issuer);throw new AssertionError();}
            catch(IllegalStateException expected){check(issuer.get()==1<<20);}
        }
        check(!inbox.complete(0,1)&&!inbox.cancel(0));
        System.out.println("JAVA_OWNER_PUMP_PASS 20000 completions; 256 cancel/complete races; interruption, lifecycle and 16 exhausted reservations and 10000 domain denials checked");
    }
}
