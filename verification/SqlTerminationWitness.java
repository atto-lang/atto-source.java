package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.oreslang.compiler.sql.SqlAsyncOwnedSessionV1.Drain.*;

public final class SqlTerminationWitness {
    static final Object OWNER=new Object(), SUPERVISOR=new Object();
    static final String SCHEMA="a".repeat(64);
    static int checks;
    static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    static void reject(Runnable r,String code){checks++;try{r.run();}catch(IllegalArgumentException|IllegalStateException e){if(!e.getMessage().contains(code))throw e;return;}throw new AssertionError(code);}
    static SqlAsyncOwnedSessionV1.Drain await(SqlAsyncOwnedSessionV1 s)throws Exception{
        long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<limit){var d=s.advanceTermination(SUPERVISOR,1);if(d==CLOSED||d==CLOSE_FAILED)return d;Thread.sleep(1);}
        throw new AssertionError("termination timeout");
    }
    static Connection db(AtomicInteger closes,boolean fail){return (Connection)Proxy.newProxyInstance(SqlTerminationWitness.class.getClassLoader(),new Class<?>[]{Connection.class},(o,m,a)->{
        if(!m.getName().equals("close"))throw new AssertionError(m.getName());closes.incrementAndGet();if(fail)throw new SQLException("close failed");return null;});}
    public static void main(String[] args)throws Exception{
        int histories=0;
        for(boolean failRead:new boolean[]{false,true})for(boolean failClose:new boolean[]{false,true})for(boolean saturated:new boolean[]{false,true})for(int repeat=0;repeat<8;repeat++){
            var budget=new SqlAsyncBudgetV1(1,1);var closes=new AtomicInteger();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var s=SqlAsyncOwnedSessionV1.open(OWNER,1,SCHEMA,db(closes,failClose),budget,SUPERVISOR);
            var blocker=new SqlAsyncReadGateV1(OWNER,1,budget);var unblock=new CountDownLatch(1);
            SqlAsyncReadGateV1.Ticket blocking=saturated?blocker.submitClose(OWNER,1,()->{if(!unblock.await(5,TimeUnit.SECONDS))throw new SQLException("timeout");return List.of();}):null;
            var t=s.submit(OWNER,1,SCHEMA,c->{entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new SQLException("timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new SQLException(e);}if(failRead)throw new SQLException("read failed");return List.of(List.of(7L));});
            try{
                eq(entered.await(5,TimeUnit.SECONDS),true);reject(()->s.advanceTermination(OWNER,1),"SUPERVISOR");reject(()->s.advanceTermination(SUPERVISOR,2),"SUPERVISOR");
                eq(s.advanceTermination(SUPERVISOR,1),DRAINING);eq(budget.availableReads(),0);
                reject(()->s.poll(OWNER,1,t),"TERMINATED");reject(()->s.submit(OWNER,1,SCHEMA,c->List.of()),"TERMINATED");reject(()->s.closeAsync(OWNER,1),"TERMINATED");reject(()->s.cancel(OWNER,1,t),"TERMINATED");
                eq(closes.get(),0);release.countDown();
                if(saturated){long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);var status=DRAINING;while(status==DRAINING&&System.nanoTime()<deadline){status=s.advanceTermination(SUPERVISOR,1);Thread.sleep(1);}eq(status,CLEANUP_BACKPRESSURE);eq(budget.availableReads(),1);eq(budget.availableCloses(),0);unblock.countDown();while(blocker.poll(OWNER,1,blocking).status()==SqlAsyncReadGateV1.Status.PENDING){if(System.nanoTime()>deadline)throw new AssertionError("blocker timeout");Thread.sleep(1);}}
                eq(await(s),failClose?CLOSE_FAILED:CLOSED);eq(s.advanceTermination(SUPERVISOR,1),failClose?CLOSE_FAILED:CLOSED);eq(closes.get(),1);eq(budget.availableReads(),1);eq(budget.availableCloses(),1);histories++;
            }finally{release.countDown();unblock.countDown();}
        }
        // Already completed explicit close must not run a second cleanup.
        for(boolean fail:new boolean[]{false,true}){var c=new AtomicInteger();var b=new SqlAsyncBudgetV1(1,1);var s=SqlAsyncOwnedSessionV1.open(OWNER,1,SCHEMA,db(c,fail),b,SUPERVISOR);s.closeAsync(OWNER,1);eq(await(s),fail?CLOSE_FAILED:CLOSED);eq(c.get(),1);eq(b.availableCloses(),1);}
        // Completed read may be abandoned before owner observation; no result is exposed.
        for (boolean fail:new boolean[]{false,true}) {
            var c=new AtomicInteger();var b=new SqlAsyncBudgetV1(1,1);var s=SqlAsyncOwnedSessionV1.open(OWNER,1,SCHEMA,db(c,fail),b,SUPERVISOR);
            var workDone=new CountDownLatch(1);
            var ticket=s.submit(OWNER,1,SCHEMA,db->{workDone.countDown();return List.of(List.of(7L));});
            eq(workDone.await(5,TimeUnit.SECONDS),true);eq(await(s),fail?CLOSE_FAILED:CLOSED);
            reject(()->s.poll(OWNER,1,ticket),"TERMINATED");eq(c.get(),1);eq(b.availableReads(),1);
            var c2=new AtomicInteger();var s2=SqlAsyncOwnedSessionV1.open(OWNER,1,SCHEMA,db(c2,fail),b,SUPERVISOR);
            var close=s2.closeAsync(OWNER,1);long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            var result=s2.poll(OWNER,1,close);while(result.status()==SqlAsyncReadGateV1.Status.PENDING){if(System.nanoTime()>deadline)throw new AssertionError("close timeout");Thread.sleep(1);result=s2.poll(OWNER,1,close);}
            eq(result.status(),fail?SqlAsyncReadGateV1.Status.FAILED:SqlAsyncReadGateV1.Status.READY);
            eq(s2.advanceTermination(SUPERVISOR,1),fail?CLOSE_FAILED:CLOSED);eq(c2.get(),1);eq(b.availableCloses(),1);
        }
        System.out.println("PASS termination drain: "+histories+" histories, "+checks+" checks");
    }
}
