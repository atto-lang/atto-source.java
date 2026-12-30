package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded actual histories; dispatch entry and physical release are distinct events. */
public final class ScalarOwnerCompletionPumpHistoryHostTest {
    private enum Op { RESERVE, COMPLETE, CANCEL, SEAL, ENTER, EXIT }
    private static final long MASK=(1L<<44)-1;
    private static final class Event {
        final Op op; final long value;
        int begin,end; long result;
        Event(Op op,long value){this.op=op;this.value=value;}
    }
    private static void check(boolean ok){if(!ok)throw new AssertionError("history regression");}
    private static final class Model {
        final int[] generation,phase; final long[] value;
        final ArrayDeque<Integer> free=new ArrayDeque<>(),ready=new ArrayDeque<>();
        int running=-1; boolean sealed;
        Model(int capacity,boolean last,boolean initialReady){
            generation=new int[capacity];phase=new int[capacity];value=new long[capacity];
            for(int i=0;i<capacity;i++){generation[i]=last?1:0;free.addLast(i);}
            reserve();if(initialReady)complete(initialTicket(),99);
        }
        long initialTicket(){return ((long)generation[0])<<16;}
        long reserve(){if(sealed||free.isEmpty())return 0;int i=free.removeFirst();phase[i]=1;return ((long)++generation[i]<<16)|i;}
        boolean valid(long t){int i=(int)(t&65535);return t!=0&&i<phase.length&&generation[i]==(t>>>16)&&phase[i]==1;}
        void release(int i){phase[i]=0;value[i]=0;if(generation[i]<2)free.addLast(i);}
        long complete(long t,long v){if(!valid(t))return 0;int i=(int)(t&65535);phase[i]=2;value[i]=v;ready.addLast(i);return 1;}
        long cancel(long t){if(!valid(t))return 0;release((int)(t&65535));return 1;}
        long enter(){if(ready.isEmpty()){for(int p:phase)if(p!=0)return 0;return sealed?-1:0;}running=ready.removeFirst();phase[running]=3;return value[running];}
        long exit(){if(running<0)return 0;release(running);running=-1;return 1;}
        long apply(Event e,long initial){return switch(e.op){case RESERVE->reserve();case COMPLETE->complete(initial,e.value);case CANCEL->cancel(initial);case SEAL->{sealed=true;yield 1;}case ENTER->enter();case EXIT->exit();};}
    }
    private static boolean matches(List<Event> events,int capacity,boolean last,boolean initialReady,long[] tokens,List<Long> cleanup,List<Long> drain){
        int[] order=new int[events.size()];boolean[] used=new boolean[order.length];
        return search(events,order,used,0,capacity,last,initialReady,tokens,cleanup,drain);
    }
    private static boolean search(List<Event> events,int[] order,boolean[] used,int depth,int capacity,boolean last,boolean initialReady,long[] tokens,List<Long> cleanup,List<Long> drain){
        if(depth==order.length){
            Model m=new Model(capacity,last,initialReady);long initial=m.initialTicket();
            for(int i:order){Event e=events.get(i);if(m.apply(e,initial)!=e.result)return false;}
            if(m.running!=-1)return false;m.sealed=true;
            for(int i=0;i<tokens.length;i++)if(m.cancel(tokens[i])!=cleanup.get(i))return false;
            List<Long> actual=new ArrayList<>();while(!m.ready.isEmpty()){actual.add(m.enter());m.exit();}
            return m.enter()==-1&&actual.equals(drain);
        }
        for(int i=0;i<order.length;i++)if(!used[i]){
            boolean eligible=true;
            for(int j=0;j<order.length;j++)if(!used[j]&&events.get(j).end<events.get(i).begin)eligible=false;
            if(!eligible)continue;used[i]=true;order[depth]=i;
            if(search(events,order,used,depth+1,capacity,last,initialReady,tokens,cleanup,drain))return true;
            used[i]=false;
        }
        return false;
    }
    private static void producer(ScalarOwnerCompletionPump p,long x,Event e,AtomicInteger clock,CountDownLatch start)throws InterruptedException{
        check(start.await(5,TimeUnit.SECONDS));e.begin=clock.incrementAndGet();Thread.yield();
        e.result=switch(e.op){case RESERVE->p.reserve();case COMPLETE->p.complete(x,e.value)?1:0;case CANCEL->p.cancel(x)?1:0;case SEAL->{p.seal();yield 1;}default->throw new AssertionError();};
        e.end=clock.incrementAndGet();
    }
    // Force producer work inside the physical callback interval. This is a
    // host test barrier, not a permitted blocking guest callback policy.
    private static int forcedOverlap()throws Exception{
        int cases=0;
        try(var pool=Executors.newSingleThreadExecutor()){
            for(int capacity:new int[]{1,2})for(boolean fault:new boolean[]{false,true})for(int i=0;i<128;i++){
                var p=new ScalarOwnerCompletionPump(capacity,2);
                long first=p.reserve();check(first!=0&&p.complete(first,7));
                var entered=new CountDownLatch(1);
                var producer=pool.submit(()->{
                    check(entered.await(5,TimeUnit.SECONDS));
                    long next=p.reserve();check((next!=0)==(capacity==2));
                    if(next!=0)check(p.complete(next,8));
                    check(!p.cancel(first)&&!p.complete(first,9));p.seal();return null;
                });
                try{
                    var result=p.runOne(0,v->{
                        check(v==7);entered.countDown();
                        try{
                            producer.get(5,TimeUnit.SECONDS);
                            check(p.runOne(0,w->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.BUSY);
                        }catch(Exception e){throw new AssertionError(e);}
                        if(fault)throw new IllegalStateException("forced callback fault");
                    });
                    check(!fault&&result==ScalarOwnerCompletionPump.Result.RAN);
                }catch(IllegalStateException e){check(fault&&e.getMessage().equals("forced callback fault"));}
                producer.get(5,TimeUnit.SECONDS);check(p.reserve()==0);
                if(capacity==2)check(p.runOne(0,v->check(v==8))==ScalarOwnerCompletionPump.Result.RAN);
                check(p.runOne(0,v->{throw new AssertionError();})==ScalarOwnerCompletionPump.Result.DRAINED);cases++;
            }
        }
        return cases;
    }
    public static void main(String[] args)throws Exception{
        int histories=0,operations=0,overlaps=0,dispatches=0,controls=0;
        try(var pool=Executors.newFixedThreadPool(2)){
            for(int repeat=0;repeat<8;repeat++)for(int capacity:new int[]{1,2})for(boolean last:new boolean[]{false,true})for(boolean initialReady:new boolean[]{false,true})
            for(Op a:List.of(Op.RESERVE,Op.COMPLETE,Op.CANCEL,Op.SEAL))for(Op b:List.of(Op.RESERVE,Op.COMPLETE,Op.CANCEL,Op.SEAL)){
                var p=new ScalarOwnerCompletionPump(capacity,2);
                if(last)for(int i=0;i<capacity;i++){long t=p.reserve();check(t!=0&&p.cancel(t));}
                long x=p.reserve();check(x!=0);if(initialReady)check(p.complete(x,99));
                Event e1=new Event(a,101),e2=new Event(b,102),enter=new Event(Op.ENTER,0),exit=new Event(Op.EXIT,0);
                AtomicInteger clock=new AtomicInteger();CountDownLatch start=new CountDownLatch(1);
                var one=pool.submit(()->{producer(p,x,e1,clock,start);return null;});
                var two=pool.submit(()->{producer(p,x,e2,clock,start);return null;});
                start.countDown();enter.begin=clock.incrementAndGet();
                if((repeat&1)==0)Thread.yield();
                var outcome=p.runOne(0,v->{enter.result=v;enter.end=clock.incrementAndGet();Thread.yield();exit.begin=clock.incrementAndGet();exit.result=1;});
                List<Event> events=new ArrayList<>(List.of(e1,e2,enter));
                if(outcome==ScalarOwnerCompletionPump.Result.RAN){exit.end=clock.incrementAndGet();events.add(exit);dispatches++;}
                else{check(outcome==ScalarOwnerCompletionPump.Result.TIMEOUT||outcome==ScalarOwnerCompletionPump.Result.DRAINED);enter.result=outcome==ScalarOwnerCompletionPump.Result.DRAINED?-1:0;enter.end=clock.incrementAndGet();}
                one.get(5,TimeUnit.SECONDS);two.get(5,TimeUnit.SECONDS);
                long[] raw={x,a==Op.RESERVE?e1.result:0,b==Op.RESERVE?e2.result:0};long[] tokens=new long[3];
                for(int i=0;i<3;i++){check(raw[i]==0||(raw[i]>>>44)==(x>>>44));tokens[i]=raw[i]&MASK;}
                if(a==Op.RESERVE)e1.result&=MASK;if(b==Op.RESERVE)e2.result&=MASK;
                p.seal();check(p.reserve()==0);List<Long> cleanup=new ArrayList<>(),drain=new ArrayList<>();
                for(long t:raw)cleanup.add(p.cancel(t)?1L:0L);
                for(;;){var r=p.runOne(0,drain::add);if(r==ScalarOwnerCompletionPump.Result.DRAINED)break;check(r==ScalarOwnerCompletionPump.Result.RAN&&drain.size()<=capacity);}
                check(matches(events,capacity,last,initialReady,tokens,cleanup,drain));
                histories++;operations+=events.size();
                for(int i=0;i<events.size();i++)for(int j=i+1;j<events.size();j++)if(events.get(i).begin<events.get(j).end&&events.get(j).begin<events.get(i).end)overlaps++;
                // Make the recorded entry result impossible, independent of timing.
                long saved=enter.result;enter.result=999;check(!matches(events,capacity,last,initialReady,tokens,cleanup,drain));enter.result=saved;controls++;
            }
        }
        check(overlaps>0&&dispatches>0);
        int forced=forcedOverlap();check(forced==512);
        System.out.printf("JAVA_HISTORY_PASS histories=%d events=%d overlaps=%d dispatches=%d negative_controls=%d forced_overlap=%d%n",histories,operations,overlaps,dispatches,controls,forced);
    }
}
