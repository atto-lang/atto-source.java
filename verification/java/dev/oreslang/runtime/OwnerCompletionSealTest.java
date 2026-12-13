package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class OwnerCompletionSealTest {
    private static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args)throws InterruptedException{
        OwnerCompletionPump p=new OwnerCompletionPump(1);
        check(!p.sealedAndDrained());
        var t=p.reserve();check(t!=null);p.seal();check(!p.sealedAndDrained());
        check(p.complete(t,42)&&!p.sealedAndDrained());
        check(p.runOne(0,v->{check(v==42&&!p.sealedAndDrained());})==OwnerCompletionPump.Result.RAN);
        check(p.sealedAndDrained()&&p.reserve()==null&&!p.complete(t,0)&&!p.cancel(t));
        for(int round=0;round<128;round++){
            OwnerCompletionPump q=new OwnerCompletionPump(8);
            var anchor=q.reserve();check(anchor!=null);
            AtomicBoolean start=new AtomicBoolean();
            AtomicInteger accepted=new AtomicInteger(),cancelled=new AtomicInteger(),published=new AtomicInteger();
            AtomicReference<Throwable> failure=new AtomicReference<>();
            boolean[] expected=new boolean[17],seen=new boolean[17];
            Thread[] threads=new Thread[3];
            for(int j=0;j<2;j++){
                final int id=j;
                threads[j]=new Thread(()->{
                    try{
                        while(!start.get())Thread.onSpinWait();
                        for(int i=0;i<8;i++){
                            var ticket=q.reserve();if(ticket==null)continue;
                            accepted.incrementAndGet();int value=1+id*8+i;
                            if(i%2==0){check(q.cancel(ticket));cancelled.incrementAndGet();}
                            else{check(q.complete(ticket,value));expected[value]=true;published.incrementAndGet();}
                        }
                    }catch(Throwable ex){failure.compareAndSet(null,ex);}
                });
            }
            threads[2]=new Thread(()->{while(!start.get())Thread.onSpinWait();q.seal();});
            for(Thread th:threads)th.start();start.set(true);
            for(Thread th:threads)th.join();if(failure.get()!=null)throw new AssertionError(failure.get());
            check(!q.sealedAndDrained()&&q.reserve()==null&&q.complete(anchor,0));expected[0]=true;
            int received=0;
            while(q.runOne(0,v->{check(v>=0&&v<seen.length&&expected[(int)v]&&!seen[(int)v]&&!q.sealedAndDrained());seen[(int)v]=true;})==OwnerCompletionPump.Result.RAN)received++;
            check(Arrays.equals(expected,seen)&&received==published.get()+1&&accepted.get()==cancelled.get()+published.get());
            check(q.sealedAndDrained()&&q.reserve()==null&&!q.cancel(anchor));q.seal();check(q.sealedAndDrained());
        }
        System.out.println("JAVA_OWNER_SEAL_PASS rounds=128 attempts=2048");
    }
}
