package dev.oreslang.compiler.sql;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.oreslang.compiler.sql.SqlAsyncReadGateV1.Status.*;

public final class SqlAsyncShutdownWitness {
    private static final Object OWNER = new Object(), FOREIGN = new Object();
    private static int checks;
    private static void eq(Object a, Object b) {
        checks++;
        if (!java.util.Objects.equals(a,b)) throw new AssertionError(a+" != "+b);
    }
    private static void rejects(Runnable action, String code) {
        checks++;
        try { action.run(); } catch (IllegalArgumentException | IllegalStateException e) {
            if (!e.getMessage().contains(code)) throw new AssertionError(e);
            return;
        }
        throw new AssertionError("expected "+code);
    }
    private static SqlAsyncReadGateV1.Completion await(SqlAsyncReadGateV1 g, SqlAsyncReadGateV1.Ticket t) throws Exception {
        long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime()<limit) {
            var result=g.poll(OWNER,1,t);
            if (result.status()!=PENDING) return result;
            Thread.sleep(1);
        }
        throw new AssertionError("timeout");
    }
    public static void main(String[] args) throws Exception {
        int histories=0;
        for (boolean cancel:new boolean[]{false,true}) for (boolean failRead:new boolean[]{false,true})
            for (boolean failClose:new boolean[]{false,true}) for (int repeat=0;repeat<16;repeat++) {
                var gate=new SqlAsyncReadGateV1(OWNER,1);
                var readEntered=new CountDownLatch(1); var readRelease=new CountDownLatch(1);
                var closeEntered=new CountDownLatch(1); var closeRelease=new CountDownLatch(1);
                var closes=new AtomicInteger(); Thread caller=Thread.currentThread();
                var read=gate.submit(OWNER,1,()->{
                    if (Thread.currentThread()==caller) throw new AssertionError("inline read");
                    readEntered.countDown();
                    if (!readRelease.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("read timeout");
                    if (failRead) throw new java.sql.SQLException("read failed");
                    return List.of(List.of(7L));
                });
                SqlAsyncReadGateV1.Work close=()->{
                    if (Thread.currentThread()==caller) throw new AssertionError("inline close");
                    closes.incrementAndGet(); closeEntered.countDown();
                    if (!closeRelease.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("close timeout");
                    if (failClose) throw new java.sql.SQLException("close failed");
                    return List.of();
                };
                try {
                    eq(readEntered.await(5,TimeUnit.SECONDS),true);
                    rejects(()->gate.submitClose(OWNER,1,close),"BUSY");
                    rejects(()->gate.submitClose(FOREIGN,1,close),"OWNER");
                    eq(closes.get(),0);
                    if (cancel) eq(gate.cancel(OWNER,1,read),true);
                    rejects(()->gate.submitClose(OWNER,1,close),"BUSY");
                } finally {readRelease.countDown();}
                eq(await(gate,read).status(),cancel?CANCELLED:failRead?FAILED:READY);
                var ticket=gate.submitClose(OWNER,1,close);
                try {
                    eq(closeEntered.await(5,TimeUnit.SECONDS),true);
                    eq(ticket.serial(),Long.MAX_VALUE);
                    eq(gate.cancel(OWNER,1,ticket),false);
                    eq(gate.poll(OWNER,1,ticket).status(),PENDING);
                    eq(gate.poll(OWNER,1,new SqlAsyncReadGateV1.Ticket(1,Long.MAX_VALUE)).status(),STALE);
                    eq(gate.poll(OWNER,1,read).status(),STALE);
                    rejects(()->gate.submit(OWNER,1,()->List.of()),"RETIRED");
                    rejects(()->gate.submitClose(OWNER,1,close),"BUSY");
                    eq(gate.retire(OWNER,1),false);
                } finally {closeRelease.countDown();}
                var result=await(gate,ticket);eq(result.status(),failClose?FAILED:READY);eq(result.rows(),List.of());
                eq(gate.poll(OWNER,1,ticket).status(),STALE);eq(closes.get(),1);
                rejects(()->gate.submitClose(OWNER,1,close),"CLOSED");
                rejects(()->gate.submit(OWNER,1,()->List.of()),"RETIRED");
                histories++;
            }
        System.out.println("PASS async shutdown: "+histories+" worker histories, "+checks+" checks");
    }
}
