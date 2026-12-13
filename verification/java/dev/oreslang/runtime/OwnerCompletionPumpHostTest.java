package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

public final class OwnerCompletionPumpHostTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static FutureTask<Void> start(Runnable task){
        FutureTask<Void> f=new FutureTask<>(task,null);new Thread(f).start();return f;
    }
    public static void main(String[] args)throws Exception{
        var p=new OwnerCompletionPump(1);var q=new OwnerCompletionPump(1);
        var a=p.reserve();check(a!=null&&p.reserve()==null);
        var foreignTicket=q.reserve();check(foreignTicket!=null);
        check(!q.complete(a,1)&&!q.cancel(a));
        check(!p.complete(foreignTicket,1)&&!p.cancel(foreignTicket));
        check(q.complete(foreignTicket,19));
        check(q.runOne(0,v->check(v==19))==OwnerCompletionPump.Result.RAN);
        check(p.cancel(a));
        var b=p.reserve();check(b!=null&&!p.complete(a,1)&&!p.cancel(a));check(p.complete(b,42));check(!p.complete(b,43)&&!p.cancel(b));
        var foreign=new FutureTask<>(()->p.runOne(0,v->{throw new AssertionError();}));new Thread(foreign).start();check(foreign.get()==OwnerCompletionPump.Result.FOREIGN);
        check(p.runOne(0,v->{check(v==42&&p.reserve()==null);try{check(p.runOne(0,w->{throw new AssertionError();})==OwnerCompletionPump.Result.BUSY);}catch(InterruptedException e){throw new AssertionError(e);}})==OwnerCompletionPump.Result.RAN);
        var c=p.reserve();check(c!=null&&p.complete(c,7));
        try{p.runOne(0,v->{throw new IllegalStateException("callback");});throw new AssertionError();}catch(IllegalStateException expected){check(expected.getMessage().equals("callback"));}
        var d=p.reserve();check(d!=null);p.seal();check(p.reserve()==null);check(p.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.TIMEOUT);
        check(p.complete(d,9));check(p.runOne(0,v->check(v==9))==OwnerCompletionPump.Result.RAN);check(p.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);check(p.reserve()==null);
        var interrupt=new OwnerCompletionPump(1);Thread.currentThread().interrupt();
        try{interrupt.runOne(0,v->{throw new AssertionError();});throw new AssertionError();}catch(InterruptedException expected){check(!Thread.currentThread().isInterrupted());}
        var e=interrupt.reserve();check(e!=null);interrupt.seal();var canceller=start(()->check(interrupt.cancel(e)));check(interrupt.runOne(2000,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);canceller.get();
        for(int i=0;i<256;i++){
            var race=new OwnerCompletionPump(1);var t=race.reserve();check(t!=null);var wins=new AtomicInteger();
            var x=start(()->{if(race.complete(t,11))wins.incrementAndGet();});var y=start(()->{if(race.cancel(t))wins.incrementAndGet();});x.get();y.get();check(wins.get()==1);race.seal();
            var r=race.runOne(0,v->check(v==11));check(r==OwnerCompletionPump.Result.RAN||r==OwnerCompletionPump.Result.DRAINED);check(race.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
        }
        var inbox=new OwnerCompletionPump(8);int producers=4,each=5000;List<FutureTask<Void>> jobs=new ArrayList<>();
        for(int i=0;i<producers;i++){final int id=i;jobs.add(start(()->{for(int n=1;n<=each;n++){for(;;){var t=inbox.reserve();if(t!=null){check(inbox.complete(t,((long)id<<32)|n));break;}Thread.yield();}}}));}
        int[] seen=new int[producers];for(int i=0;i<producers*each;i++)check(inbox.runOne(2000,v->{int id=(int)(v>>>32);check(id>=0&&id<producers&&(v&0xffffffffL)==++seen[id]);})==OwnerCompletionPump.Result.RAN);
        for(var job:jobs)job.get();for(int n:seen)check(n==each);inbox.seal();check(inbox.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
        var exhausted=new OwnerCompletionPump(8,2);var first=new ArrayList<OwnerCompletionPump.Ticket>();var second=new ArrayList<OwnerCompletionPump.Ticket>();
        for(int i=0;i<8;i++){var t=exhausted.reserve();check(t!=null);first.add(t);}check(exhausted.reserve()==null);
        for(var t:first)check(exhausted.cancel(t));
        for(int i=0;i<8;i++){var t=exhausted.reserve();check(t!=null);second.add(t);}check(exhausted.reserve()==null);
        for(var t:first)check(!exhausted.cancel(t)&&!exhausted.complete(t,99));
        for(int i=0;i<8;i++){if(i%2==0)check(exhausted.cancel(second.get(i)));else check(exhausted.complete(second.get(i),i));}
        check(exhausted.reserve()==null);
        for(int i=1;i<8;i+=2){final int n=i;
            if(i==3){try{exhausted.runOne(0,v->{check(v==n);throw new IllegalStateException("exhaust");});throw new AssertionError();}catch(IllegalStateException expected){check(expected.getMessage().equals("exhaust"));}}
            else check(exhausted.runOne(0,v->check(v==n))==OwnerCompletionPump.Result.RAN);
            check(exhausted.reserve()==null);
        }
        for(var t:second)check(!exhausted.cancel(t)&&!exhausted.complete(t,99));
        exhausted.seal();check(exhausted.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
        System.out.println("JAVA_OWNER_PUMP_PASS 20000 completions; 256 cancel/complete races; interruption, lifecycle and 16 exhausted reservations checked");
    }
}
