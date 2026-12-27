package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class SqlOwnedReadSessionWitness {
    private static final String SCHEMA="a".repeat(64), OTHER="b".repeat(64);
    private static final Object OWNER=new Object(), FOREIGN=new Object();
    private static int checks;
    private static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    @FunctionalInterface interface Attempt { void run() throws SQLException; }
    private static void reject(Attempt a,String code) throws SQLException {
        checks++;
        try{a.run();}catch(SQLException|IllegalArgumentException|IllegalStateException e){if(!e.getMessage().contains(code))throw new AssertionError(e);return;}
        throw new AssertionError("expected "+code);
    }
    private static final class Fixture {
        final AtomicInteger closes=new AtomicInteger(), reads=new AtomicInteger();
        final Connection conn;
        Fixture(boolean failClose){conn=(Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},(o,m,a)->{
            if(m.getName().equals("close")){closes.incrementAndGet();if(failClose)throw new SQLException("close failed");return null;}
            throw new AssertionError(m.getName());
        });}
        SqlOwnedReadSessionV1 open(){return SqlOwnedReadSessionV1.open(OWNER,1,SCHEMA,SCHEMA,conn);}
        List<List<Object>> read(Connection c){if(c!=conn)throw new AssertionError("foreign connection");reads.incrementAndGet();return List.of(List.of(7L));}
    }
    public static void main(String[] args) throws Exception {
        int histories=0;
        for(int code=0;code<6*6*6*6;code++){
            Fixture f=new Fixture(false);var s=f.open();boolean closed=false;int reads=0,closes=0,n=code;
            for(int step=0;step<4;step++){
                int action=n%6;n/=6;
                switch(action){
                    case 0 -> {if(closed)reject(()->s.read(OWNER,1,SCHEMA,f::read),"CLOSED");else{eq(s.read(OWNER,1,SCHEMA,f::read),List.of(List.of(7L)));reads++;}}
                    case 1 -> reject(()->s.read(FOREIGN,1,SCHEMA,f::read),"OWNER_OR_SCHEMA");
                    case 2 -> reject(()->s.read(OWNER,2,SCHEMA,f::read),"OWNER_OR_SCHEMA");
                    case 3 -> reject(()->s.read(OWNER,1,OTHER,f::read),"OWNER_OR_SCHEMA");
                    case 4 -> {s.close(OWNER,1);if(!closed){closed=true;closes++;}}
                    case 5 -> reject(()->s.close(FOREIGN,1),"OWNER_OR_SCHEMA");
                    default -> throw new AssertionError();
                }
                eq(f.reads.get(),reads);eq(f.closes.get(),closes);
            }
            s.close(OWNER,1);eq(f.closes.get(),1);histories++;
        }
        Fixture invalid=new Fixture(false);
        reject(()->SqlOwnedReadSessionV1.open(OWNER,1,SCHEMA,OTHER,invalid.conn),"ADMISSION");
        reject(()->SqlOwnedReadSessionV1.open(OWNER,0,SCHEMA,SCHEMA,invalid.conn),"ADMISSION");eq(invalid.closes.get(),0);
        Fixture failure=new Fixture(true);var failed=failure.open();
        try{failed.read(OWNER,1,SCHEMA,c->{throw new SQLException("read failed");});throw new AssertionError();}
        catch(SQLException e){eq(e.getMessage(),"read failed");eq(e.getSuppressed().length,1);eq(e.getSuppressed()[0].getMessage(),"close failed");}
        reject(()->failed.read(OWNER,1,SCHEMA,failure::read),"CLOSED");reject(()->failed.close(OWNER,1),"CLOSE_UNCERTAIN");eq(failure.closes.get(),1);
        Fixture closing=new Fixture(true);var terminal=closing.open();reject(()->terminal.close(OWNER,1),"close failed");
        reject(()->terminal.read(OWNER,1,SCHEMA,closing::read),"CLOSED");reject(()->terminal.close(OWNER,1),"CLOSE_UNCERTAIN");eq(closing.closes.get(),1);
        Fixture racing=new Fixture(false);var concurrent=racing.open();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newSingleThreadExecutor()){
            var running=pool.submit(()->concurrent.read(OWNER,1,SCHEMA,c->{entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new SQLException("timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new SQLException(e);}return racing.read(c);}));
            try{eq(entered.await(5,TimeUnit.SECONDS),true);reject(()->concurrent.close(OWNER,1),"BUSY");reject(()->concurrent.read(OWNER,1,SCHEMA,racing::read),"BUSY");eq(racing.closes.get(),0);}finally{release.countDown();}
            eq(running.get(5,TimeUnit.SECONDS),List.of(List.of(7L)));
        }
        concurrent.close(OWNER,1);eq(racing.closes.get(),1);
        Fixture nested=new Fixture(false);var reentrant=nested.open();
        eq(reentrant.read(OWNER,1,SCHEMA,c->{reject(()->reentrant.close(OWNER,1),"BUSY");return nested.read(c);}),List.of(List.of(7L)));
        reentrant.close(OWNER,1);eq(nested.closes.get(),1);
        System.out.println("PASS owner session: "+histories+" histories, "+checks+" checks; actual concurrent and reentrant exclusion");
    }
}
