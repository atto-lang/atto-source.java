package dev.oreslang.runtime;

public final class OwnerCompletionFreeIndexTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static void boundaries() throws Exception {
        var signed=OwnerCompletionPump.withSeed(1,Long.MAX_VALUE-1);
        var a=signed.reserve();check(a!=null&&signed.cancel(a));
        var b=signed.reserve();check(b!=null&&!signed.complete(a,1)&&signed.cancel(b));
        var c=signed.reserve();check(c!=null&&signed.complete(c,42));
        check(signed.runOne(0,v->check(v==42))==OwnerCompletionPump.Result.RAN);
        var exhausted=OwnerCompletionPump.withSeed(2,-2L);
        var x=exhausted.reserve();var y=exhausted.reserve();
        check(x!=null&&y!=null&&exhausted.reserve()==null);
        check(exhausted.cancel(x)&&exhausted.complete(y,7));
        check(exhausted.reserve()==null);
        check(exhausted.runOne(0,v->check(v==7))==OwnerCompletionPump.Result.RAN);
        check(exhausted.reserve()==null&&!exhausted.complete(x,9)&&!exhausted.cancel(y));
        exhausted.seal();
        check(exhausted.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
        var noSlots=OwnerCompletionPump.withSeed(2,-1L);
        check(noSlots.reserve()==null);noSlots.seal();
        check(noSlots.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
    }
    private static void churn() throws Exception {
        final int cap=64, rounds=1024;
        var p=new OwnerCompletionPump(cap);
        var old=new OwnerCompletionPump.Ticket[cap];
        for(int r=0;r<rounds;r++){
            var tickets=new OwnerCompletionPump.Ticket[cap];
            for(int i=0;i<cap;i++){
                tickets[i]=p.reserve();check(tickets[i]!=null);
                if(old[i]!=null)check(!p.complete(old[i],-1)&&!p.cancel(old[i]));
            }
            check(p.reserve()==null);
            for(int i=0;i<cap;i++)if((i&1)==0)check(p.cancel(tickets[i]));else check(p.complete(tickets[i],i));
            for(int i=1;i<cap;i+=2){final int expected=i;check(p.runOne(0,v->check(v==expected))==OwnerCompletionPump.Result.RAN);}
            old=tickets;
        }
        p.seal();check(p.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
    }
    public static void main(String[] args)throws Exception{
        boundaries();churn();
        System.out.println("JAVA_OWNER_FREE_INDEX_PASS reservations=65536 boundary_cases=3");
    }
}
