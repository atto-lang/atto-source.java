package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.oreslang.compiler.sql.SqlAsyncReadGateV1.Status.*;

public final class SqlAsyncOwnedSessionWitness {
    static final Object OWNER=new Object();
    static final String SCHEMA="a".repeat(64);
    static int checks;
    static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    static void reject(Runnable action,String code){checks++;try{action.run();}catch(IllegalArgumentException|IllegalStateException e){if(!e.getMessage().contains(code))throw e;return;}throw new AssertionError(code);}
    static SqlAsyncReadGateV1.Completion await(SqlAsyncOwnedSessionV1 s,SqlAsyncReadGateV1.Ticket ticket)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<until){var r=s.poll(OWNER,1,ticket);if(r.status()!=PENDING)return r;Thread.sleep(1);}
        throw new AssertionError("timeout");
    }
    public static void main(String[] args)throws Exception{
        int histories=0;
        for(boolean cancel:new boolean[]{false,true})for(boolean failRead:new boolean[]{false,true})
            for(boolean failClose:new boolean[]{false,true})for(int repeat=0;repeat<16;repeat++){
                var caller=Thread.currentThread();var closes=new AtomicInteger();var reads=new AtomicInteger();
                Connection db=(Connection)Proxy.newProxyInstance(SqlAsyncOwnedSessionWitness.class.getClassLoader(),new Class<?>[]{Connection.class},(o,m,a)->{
                    if(!m.getName().equals("close"))throw new AssertionError(m.getName());
                    if(Thread.currentThread()==caller)throw new AssertionError("inline driver close");
                    closes.incrementAndGet();if(failClose)throw new SQLException("injected close failure");return null;
                });
                var s=SqlAsyncOwnedSessionV1.open(OWNER,1,SCHEMA,db);
                var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
                SqlOwnedReadSessionV1.ReadWork work=c->{
                    if(c!=db||Thread.currentThread()==caller)throw new AssertionError("invalid worker");
                    reads.incrementAndGet();entered.countDown();
                    try{if(!release.await(5,TimeUnit.SECONDS))throw new SQLException("timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new SQLException(e);}
                    if(failRead)throw new SQLException("injected read failure");return List.of(List.of(7L));
                };
                reject(()->s.submit(new Object(),1,SCHEMA,work),"OWNER_OR_SCHEMA");
                reject(()->s.submit(OWNER,2,SCHEMA,work),"OWNER_OR_SCHEMA");
                reject(()->s.submit(OWNER,1,"b".repeat(64),work),"OWNER_OR_SCHEMA");
                eq(reads.get(),0);eq(closes.get(),0);
                var read=s.submit(OWNER,1,SCHEMA,work);
                try{
                    eq(entered.await(5,TimeUnit.SECONDS),true);
                    reject(()->s.closeAsync(OWNER,1),"BUSY");
                    reject(()->s.closeAsync(new Object(),1),"OWNER");
                    if(cancel)eq(s.cancel(OWNER,1,read),true);
                    eq(closes.get(),0);
                }finally{release.countDown();}
                var result=await(s,read);eq(result.status(),cancel?CANCELLED:failRead?FAILED:READY);
                eq(result.rows(),!cancel&&!failRead?List.of(List.of(7L)):List.of());
                eq(closes.get(),failRead?1:0);
                var close=s.closeAsync(OWNER,1);
                eq(s.cancel(OWNER,1,close),false);
                eq(await(s,close).status(),failClose?FAILED:READY);
                eq(closes.get(),1);eq(reads.get(),1);
                reject(()->s.closeAsync(OWNER,1),"CLOSED");
                reject(()->s.submit(OWNER,1,SCHEMA,work),"RETIRED");
                eq(s.poll(OWNER,1,read).status(),STALE);eq(s.poll(OWNER,1,close).status(),STALE);histories++;
            }
        System.out.println("PASS async owned session: "+histories+" histories, "+checks+" checks");
    }
}
