package dev.oreslang.compiler.sql;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.*;
import static dev.oreslang.compiler.sql.SqlAsyncReadGateV1.Status.*;

public final class SqlAsyncBudgetWitness {
    private static final Object OWNER = new Object();
    private static int checks;
    private static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    private static void reject(Runnable work,String code){checks++;try{work.run();}catch(IllegalArgumentException|IllegalStateException e){if(!e.getMessage().contains(code))throw new AssertionError(e);return;}throw new AssertionError("expected "+code);}
    private static SqlAsyncReadGateV1.Completion await(SqlAsyncReadGateV1 g,SqlAsyncReadGateV1.Ticket t)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){var r=g.poll(OWNER,1,t);if(r.status()!=PENDING)return r;Thread.sleep(1);}
        throw new AssertionError("timeout");
    }
    record Accepted(SqlAsyncReadGateV1 gate,SqlAsyncReadGateV1.Ticket ticket){}
    public static void main(String[] args)throws Exception{
        int histories=0;
        reject(()->new SqlAsyncBudgetV1(0,1),"LIMIT");reject(()->new SqlAsyncBudgetV1(1,4097),"LIMIT");
        for(int cap=1;cap<=3;cap++)for(boolean fail:new boolean[]{false,true})for(int repeat=0;repeat<16;repeat++){
            var budget=new SqlAsyncBudgetV1(cap,1);var barrier=new CyclicBarrier(8);var release=new CountDownLatch(1);
            var cleanupRelease=new CountDownLatch(1);var cleanupEntered=new CountDownLatch(1);
            var accepted=new ArrayList<Accepted>();var gates=new ArrayList<SqlAsyncReadGateV1>();
            try(var pool=Executors.newFixedThreadPool(8)){
                var futures=new ArrayList<Future<Accepted>>();
                for(int i=0;i<8;i++){
                    var gate=new SqlAsyncReadGateV1(OWNER,1,budget);gates.add(gate);
                    futures.add(pool.submit(()->{barrier.await(5,TimeUnit.SECONDS);try{
                        var t=gate.submit(OWNER,1,()->{if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("timeout");if(fail)throw new java.sql.SQLException("injected");return List.of(List.of(7L));});return new Accepted(gate,t);
                    }catch(IllegalStateException e){if(!e.getMessage().contains("BACKPRESSURE"))throw e;return null;}}));
                }
                for(var f:futures){var a=f.get(5,TimeUnit.SECONDS);if(a!=null)accepted.add(a);}
                eq(accepted.size(),cap);eq(budget.availableReads(),0);eq(budget.availableCloses(),1);
                var first=accepted.get(0);eq(first.gate().cancel(OWNER,1,first.ticket()),true);eq(budget.availableReads(),0);
                var other=new SqlAsyncReadGateV1(OWNER,1,budget);
                reject(()->other.submit(OWNER,1,()->List.of()),"BACKPRESSURE");
                var closing=new SqlAsyncReadGateV1(OWNER,1,budget);
                var close=closing.submitClose(OWNER,1,()->{cleanupEntered.countDown();if(!cleanupRelease.await(5,TimeUnit.SECONDS))throw new IllegalStateException("timeout");return List.of();});
                try{
                    eq(cleanupEntered.await(5,TimeUnit.SECONDS),true);eq(budget.availableCloses(),0);
                    reject(()->other.submitClose(OWNER,1,()->List.of()),"BACKPRESSURE");eq(closing.cancel(OWNER,1,close),false);
                    eq(closing.poll(OWNER,1,new SqlAsyncReadGateV1.Ticket(1,Long.MAX_VALUE)).status(),STALE);
                    eq(budget.availableCloses(),0);eq(budget.availableReads(),0);
                    release.countDown();
                    for(int i=0;i<accepted.size();i++){
                        var a=accepted.get(i);eq(await(a.gate(),a.ticket()).status(),i==0?CANCELLED:fail?FAILED:READY);
                        eq(budget.availableReads(),i+1);eq(a.gate().poll(OWNER,1,a.ticket()).status(),STALE);eq(budget.availableReads(),i+1);
                    }
                    var retry=other.submit(OWNER,1,()->List.of());eq(retry.serial(),1L);eq(await(other,retry).status(),READY);eq(budget.availableReads(),cap);
                }finally{cleanupRelease.countDown();}
                eq(await(closing,close).status(),READY);eq(budget.availableCloses(),1);
                var retryClose=other.submitClose(OWNER,1,()->List.of());eq(await(other,retryClose).status(),READY);eq(budget.availableCloses(),1);
                eq(budget.availableReads(),cap);histories++;
            }finally{release.countDown();cleanupRelease.countDown();}
        }
        System.out.println("PASS shared async credits: "+histories+" concurrent admission histories, "+checks+" checks");
    }
}
