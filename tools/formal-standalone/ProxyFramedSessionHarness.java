package dev.oreslang.runtime;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import static dev.oreslang.runtime.ProxyStreamCreditLedgerV1.Direction.*;

public final class ProxyFramedSessionHarness {
    private static void check(boolean x) { if (!x) throw new AssertionError(); }
    private static void expectIO(Callable<?> c) throws Exception {
        try { c.call(); throw new AssertionError("expected IOException"); } catch (IOException expected) { }
    }
    private static void loopback() throws Exception {
        try (var server = new ServerSocket(0,1,InetAddress.getLoopbackAddress());
             var socket = new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort());
             var peer = server.accept()) {
            peer.setSoTimeout(3000);
            var s = new ProxyFramedSessionV1(socket,2,8);
            var a = s.open(FORWARD,1,8); var b = s.open(REVERSE,1,8);
            check(!s.ack(a,1));
            check(s.trySend(a,new byte[]{1,2,3}) == ProxyFramedSessionV1.Send.SENT);
            var in = new DataInputStream(peer.getInputStream());
            check(in.readInt()==3 && in.readUnsignedByte()==1 && in.readUnsignedByte()==2 && in.readUnsignedByte()==3);
            check(!s.ack(a,4) && s.ack(a,3) && s.ack(a,3) && !s.ack(a,2));
            check(s.trySend(b,new byte[]{4})==ProxyFramedSessionV1.Send.SENT);
            check(in.readInt()==1 && in.readUnsignedByte()==4);
            s.close(); check(s.retire(a)&&s.retire(b)&&!s.retire(a));
            check(s.snapshot().equals(new ProxyFramedSessionV1.Snapshot(0,0,true)));
        }
    }
    private static final class Controlled extends Socket {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final int failAt; final boolean badClose;
        int writes;
        Controlled(int failAt, boolean badClose) { this.failAt=failAt; this.badClose=badClose; }
        @Override public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] b) throws IOException {
                    if (++writes == failAt) {
                        entered.countDown();
                        try { if(!release.await(3,TimeUnit.SECONDS)) throw new IOException("timeout"); }
                        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                        throw new IOException("injected partial write");
                    }
                }
            };
        }
        @Override public synchronized void close() throws IOException { if(badClose) throw new IOException("unconfirmed"); }
    }
    private static void race(int failAt, boolean badClose) throws Exception {
        var c = new Controlled(failAt,badClose);
        var s = new ProxyFramedSessionV1(c,2,8);
        var a = s.open(FORWARD,1,8); var b = s.open(REVERSE,1,8);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = pool.submit(()->s.trySend(a,new byte[]{1,2,3,4}));
            try {
                check(c.entered.await(3,TimeUnit.SECONDS));
                check(!s.ack(a,4));
                check(s.trySend(b,new byte[]{1}) == ProxyFramedSessionV1.Send.BUSY);
                check(s.snapshot().equals(new ProxyFramedSessionV1.Snapshot(4,4,false)));
                if(badClose) expectIO(()->{s.close();return null;}); else s.close();
                check(!s.retire(a) && !s.ack(a,4));
                check(s.trySend(b,new byte[]{1}) == ProxyFramedSessionV1.Send.REJECTED);
                check(s.snapshot().equals(new ProxyFramedSessionV1.Snapshot(4,4,true)));
            } finally { c.release.countDown(); }
            try { pending.get(3,TimeUnit.SECONDS); throw new AssertionError("failure expected"); }
            catch (ExecutionException e) { check(e.getCause() instanceof IOException); }
            check(s.snapshot().equals(new ProxyFramedSessionV1.Snapshot(4,0,true)));
            if(badClose) { check(!s.retire(a)); } else { check(s.retire(a)&&s.retire(b)); }
        }
    }
    public static void main(String[] args) throws Exception {
        for(int i=0;i<100;i++){loopback();race(1,false);race(2,false);race(2,true);}
        System.out.println("400 transport scenarios PASS (100 TCP loopback, 300 controlled failures)");
    }
}
