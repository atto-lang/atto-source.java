package dev.oreslang.runtime;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

public final class OwnerCompletionContendedTest {
    static final int WARM=1024, COUNT=10000;
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void barrier(CyclicBarrier b){try{b.await();}catch(Exception e){throw new AssertionError(e);}}
    static void bench(int cap,int n,LongSupplier bytes,LongSupplier cpu)throws Exception{
        var p=new OwnerCompletionPump(cap);var b=new CyclicBarrier(n+1);
        long[] stamps=new long[n*COUNT],latency=new long[n*COUNT],alloc=new long[n+1],retries=new long[n];
        long[] cpuNanos=new long[n+1];
        long[] reserveBytes=new long[n],completeBytes=new long[n],startTick={0};
        boolean diagnostic="1".equals(System.getenv("ATTO_ALLOC_ATTRIBUTION"));
        long dispatchBytes=0;
        int[] seen=new int[n];var workers=new Thread[n];
        var failure=new AtomicReference<Throwable>();
        long epoch=System.nanoTime();
        final class Probe implements LongConsumer {
            boolean measured;int pos;
            public void accept(long v){
                int id=(int)(v>>>32),seq=(int)v;check(id>=0&&id<n&&seq==seen[id]++);
                if(measured){check(seq<COUNT);long dt=System.nanoTime()-epoch-stamps[id*COUNT+seq];check(dt>=0);latency[pos++]=dt;}
            }
        }
        var cb=new Probe();
        for(int i=0;i<n;i++){
            final int id=i;
            workers[i]=new Thread(()->{
                try{
                    var scratch=new OwnerCompletionPump.ReservationScratch();
                    for(int phase=0;phase<2;phase++){
                        boolean measured=phase==1;long rejected=0;
                        if(measured)barrier(b);
                        long cpuBefore=cpu.getAsLong();
                        long before=bytes.getAsLong();
                        int count=measured?COUNT:WARM;
                        for(int seq=0;seq<count;seq++){
                            long r0=diagnostic&&measured?bytes.getAsLong():-1;
                            while(!p.reserveInto(scratch)){rejected++;Thread.yield();}
                            if(r0>=0)reserveBytes[id]+=bytes.getAsLong()-r0;
                            if(measured){stamps[id*COUNT+seq]=System.nanoTime()-epoch;check(stamps[id*COUNT+seq]>=startTick[0]);}
                            long c0=diagnostic&&measured?bytes.getAsLong():-1;
                            check(p.completeScalar(scratch.pumpIdentity,scratch.slot,scratch.generation,((long)id<<32)|seq));
                            if(c0>=0)completeBytes[id]+=bytes.getAsLong()-c0;
                        }
                        long after=bytes.getAsLong();
                        long cpuAfter=cpu.getAsLong();
                        if(measured){alloc[id]=before<0?-1:after-before;cpuNanos[id]=cpuBefore<0?-1:cpuAfter-cpuBefore;retries[id]=rejected;}
                        barrier(b);
                    }
                }catch(Throwable ex){failure.compareAndSet(null,ex);b.reset();}
            });workers[i].setDaemon(true);workers[i].start();
        }
        for(int i=0;i<n*WARM;i++)check(p.runOne(10000,cb)==OwnerCompletionPump.Result.RAN);
        for(int x:seen)check(x==WARM);Arrays.fill(seen,0);cb.measured=true;
        barrier(b);
        long start=System.nanoTime();startTick[0]=start-epoch;
        barrier(b);
        long cpuBefore=cpu.getAsLong();
        long before=bytes.getAsLong();
        for(int i=0;i<n*COUNT;i++){
            long d0=diagnostic?bytes.getAsLong():-1;
            check(p.runOne(10000,cb)==OwnerCompletionPump.Result.RAN);
            if(d0>=0)dispatchBytes+=bytes.getAsLong()-d0;
        }
        long elapsed=System.nanoTime()-start,after=bytes.getAsLong();
        alloc[n]=before<0?-1:after-before;
        long cpuAfter=cpu.getAsLong();cpuNanos[n]=cpuBefore<0?-1:cpuAfter-cpuBefore;
        barrier(b);for(var w:workers)w.join();check(failure.get()==null);
        for(int x:seen)check(x==COUNT);check(cb.pos==n*COUNT&&elapsed>0);
        p.seal();check(p.runOne(0,cb)==OwnerCompletionPump.Result.DRAINED);
        Arrays.sort(latency);long total=0,rejected=0;
        for(long x:alloc){if(x<0){total=-1;break;}total+=x;}
        for(long x:retries)rejected+=x;
        long cpuTotal=0;for(long x:cpuNanos){if(x<0){cpuTotal=-1;break;}cpuTotal+=x;}
        System.out.printf(java.util.Locale.ROOT,"JAVA_OWNER_CPU producers=%d capacity=%d completions=%d participating_cpu_ns=%d elapsed_ns=%d%n",n,cap,n*COUNT,cpuTotal,elapsed);
        if(diagnostic&&total>=0){long r=0,c=0;for(long x:reserveBytes)r+=x;for(long x:completeBytes)c+=x;
            check(total>=r+c+dispatchBytes);
            System.out.printf(java.util.Locale.ROOT,"JAVA_ALLOC_ATTR producers=%d capacity=%d reserve_retry=%d complete=%d dispatch_callback=%d residual=%d total=%d%n",n,cap,r,c,dispatchBytes,total-r-c-dispatchBytes,total);}
        System.out.printf(java.util.Locale.ROOT,"JAVA_OWNER_CONTENDED producers=%d capacity=%d completions=%d elapsed_ns=%d retry_attempts=%d p50_ns=%d p95_ns=%d p99_ns=%d allocated_bytes=%d%n",n,cap,n*COUNT,elapsed,rejected,latency[(latency.length*50+99)/100-1],latency[(latency.length*95+99)/100-1],latency[(latency.length*99+99)/100-1],total);
    }
    static void run(LongSupplier bytes)throws Exception{run(bytes,()->-1);}
    static void run(LongSupplier bytes,LongSupplier cpu)throws Exception{
        for(int cap:new int[]{8,64})for(int n:new int[]{1,2,4,8,16})bench(cap,n,bytes,cpu);
        System.out.println("JAVA_OWNER_CONTENDED_PASS cases=10 completions=620000");
    }
    public static void main(String[] args)throws Exception{run(()->-1);}
}
