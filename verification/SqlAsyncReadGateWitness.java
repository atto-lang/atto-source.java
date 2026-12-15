package dev.oreslang.compiler.sql;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static dev.oreslang.compiler.sql.SqlAsyncReadGateV1.Status.*;

public final class SqlAsyncReadGateWitness {
    static int checks;
    static final Object OWNER = new Object(), FOREIGN = new Object();
    static void eq(Object a,Object b) { checks++; if (!java.util.Objects.equals(a,b)) throw new AssertionError(a+" != "+b); }
    static void reject(Runnable r,String code) { checks++; try { r.run(); } catch (IllegalArgumentException | IllegalStateException e) { if (!e.getMessage().contains(code)) throw e; return; } throw new AssertionError(code); }
    static SqlAsyncReadGateV1.Completion await(SqlAsyncReadGateV1 gate, SqlAsyncReadGateV1.Ticket ticket) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<deadline) { var r=gate.poll(OWNER,1,ticket); if(r.status()!=PENDING)return r; Thread.sleep(1); }
        throw new AssertionError("timeout");
    }
    public static void main(String[] args) throws Exception {
        int cases=0;
        for(boolean cancel:new boolean[]{false,true}) for(boolean fail:new boolean[]{false,true}) for(int iteration=0;iteration<32;iteration++) {
            var g=new SqlAsyncReadGateV1(OWNER,1);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            Thread caller=Thread.currentThread();
            var t=g.submit(OWNER,1,()->{ if(Thread.currentThread()==caller)throw new AssertionError("inline"); entered.countDown(); if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("timeout"); if(fail)throw new java.sql.SQLException("injected");return List.of(List.of(7L)); });
            try {
                eq(entered.await(5,TimeUnit.SECONDS),true);eq(t.serial(),1L);eq(g.poll(OWNER,1,t).status(),PENDING);
                reject(()->g.submit(OWNER,1,()->List.of()),"BUSY");eq(g.retire(OWNER,1),false);
                reject(()->g.poll(FOREIGN,1,t),"OWNER");reject(()->g.cancel(OWNER,2,t),"OWNER");
                eq(g.poll(OWNER,1,new SqlAsyncReadGateV1.Ticket(2,1)).status(),STALE);
                eq(g.cancel(OWNER,1,new SqlAsyncReadGateV1.Ticket(1,2)),false);
                var forged=new SqlAsyncReadGateV1.Ticket(1,1);
                eq(g.poll(OWNER,1,forged).status(),STALE);eq(g.cancel(OWNER,1,forged),false);
                if(cancel){eq(g.cancel(OWNER,1,t),true);eq(g.cancel(OWNER,1,t),false);eq(g.poll(OWNER,1,t).status(),PENDING);reject(()->g.submit(OWNER,1,()->List.of()),"BUSY");}
            } finally {release.countDown();}
            var r=await(g,t);eq(r.status(),cancel?CANCELLED:fail?FAILED:READY);eq(r.rows(),!cancel&&!fail?List.of(List.of(7L)):List.of());
            eq(g.poll(OWNER,1,t).status(),STALE);eq(g.cancel(OWNER,1,t),false);
            if(fail)reject(()->g.submit(OWNER,1,()->List.of()),"RETIRED");
            else {var t2=g.submit(OWNER,1,()->List.of(List.of(8L)));eq(t2.serial(),2L);eq(g.poll(OWNER,1,t).status(),STALE);eq(await(g,t2).rows(),List.of(List.of(8L)));}
            eq(g.retire(OWNER,1),true);reject(()->g.submit(OWNER,1,()->List.of()),"RETIRED");cases++;
        }
        System.out.println("PASS async read gate: "+cases+" actual worker histories, "+checks+" checks");
    }
}
