package dev.oreslang.runtime;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ReusableLongStateRegionDomainHostTest {
    private static final int LIMIT=0x7f_ffff;
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static void denied(AtomicInteger issuer){
        try{ReusableLongStateRegion.allocateDomain(issuer);throw new AssertionError();}
        catch(IllegalStateException expected){check(expected.getMessage().equals("region identity namespace exhausted"));}
    }
    public static void main(String[] args)throws Exception{
        var zero=new AtomicInteger(0);denied(zero);check(zero.get()==0);
        var negative=new AtomicInteger(-1);denied(negative);check(negative.get()==-1);
        var exhausted=new AtomicInteger(LIMIT+1);
        for(int i=0;i<10000;i++)denied(exhausted);check(exhausted.get()==LIMIT+1);
        var issuer=new AtomicInteger(LIMIT-4095);var seen=ConcurrentHashMap.<Integer>newKeySet();
        var rejections=new AtomicInteger();
        try(var pool=Executors.newFixedThreadPool(8)){
            var jobs=new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<8;i++)jobs.add(pool.submit(()->{
                for(int j=0;j<1024;j++){
                    final int id;
                    try{id=ReusableLongStateRegion.allocateDomain(issuer);}
                    catch(IllegalStateException expected){rejections.incrementAndGet();continue;}
                    check(id>=LIMIT-4095&&id<=LIMIT&&seen.add(id));
                }
            }));
            for(var job:jobs)job.get(5,TimeUnit.SECONDS);
        }
        check(seen.size()==4096&&rejections.get()==4096&&issuer.get()==LIMIT+1);
        for(int i=LIMIT-4095;i<=LIMIT;i++)check(seen.contains(i));
        denied(issuer);check(issuer.get()==LIMIT+1);
        try(var a=new ReusableLongStateRegion(1);var b=new ReusableLongStateRegion(1)){
            long handle=a.insert(42);check(a.read(handle)==42);
            try{b.read(handle);throw new AssertionError();}catch(IllegalStateException expected){check(true);}
        }
        System.out.println("REGION_DOMAIN_PASS 4096 unique final identities; 4096 concurrent denials; 10000 repeated exhaustion denials");
    }
}
