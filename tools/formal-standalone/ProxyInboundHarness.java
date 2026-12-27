package dev.oreslang.runtime;

import java.io.*;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.*;
import static dev.oreslang.runtime.ProxyStreamCreditLedgerV1.Direction.*;

public final class ProxyInboundHarness {
    private static void check(boolean x) { if(!x) throw new AssertionError(); }
    private static void valid() throws Exception {
        try(var server=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
            var socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort());
            var peer=server.accept();var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            socket.setSoTimeout(3000);peer.setSoTimeout(3000);
            var s=new ProxyFramedSessionV1(socket,2,8);var h=s.open(FORWARD,1,8);
            byte[] dst=new byte[8];var r=pool.submit(()->s.tryReadInto(dst));
            var w=pool.submit(()->s.trySend(h,new byte[]{7,8}));
            var out=new DataOutputStream(peer.getOutputStream());out.writeInt(2);out.write(new byte[]{9,10});
            var in=new DataInputStream(peer.getInputStream());check(in.readInt()==2&&in.readUnsignedByte()==7&&in.readUnsignedByte()==8);
            check(r.get(3,TimeUnit.SECONDS)==2&&Arrays.equals(Arrays.copyOf(dst,2),new byte[]{9,10}));
            check(w.get(3,TimeUnit.SECONDS)==ProxyFramedSessionV1.Send.SENT&&s.ack(h,2));s.close();check(s.retire(h));
        }
    }
    private static void invalid(byte[] data) throws Exception {
        try(var server=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
            var socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort());var peer=server.accept()) {
            socket.setSoTimeout(3000);var s=new ProxyFramedSessionV1(socket,1,8);var h=s.open(FORWARD,1,8);
            peer.getOutputStream().write(data);peer.shutdownOutput();
            try{s.tryReadInto(new byte[8]);throw new AssertionError("accepted invalid frame");}catch(IOException expected){}
            check(s.snapshot().poisoned()&&s.trySend(h,new byte[]{1})==ProxyFramedSessionV1.Send.REJECTED&&s.retire(h));
        }
    }
    private static final class Held extends Socket {
        final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        final boolean succeeds;
        Held(boolean succeeds){this.succeeds=succeeds;}
        @Override public OutputStream getOutputStream(){return OutputStream.nullOutputStream();}
        @Override public InputStream getInputStream(){return new InputStream(){
            int at;
            @Override public int read() throws IOException {
                if(at==0){entered.countDown();try{if(!release.await(3,TimeUnit.SECONDS))throw new IOException("timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}}
                if(!succeeds)throw new IOException("closed");
                byte[] frame={0,0,0,1,42};return at<frame.length?frame[at++]&255:-1;
            }
        };}
        @Override public synchronized void close(){}
    }
    private static void held(boolean succeeds) throws Exception {
        var c=new Held(succeeds);var s=new ProxyFramedSessionV1(c,1,8);var h=s.open(FORWARD,1,8);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var f=pool.submit(()->s.tryReadInto(new byte[8]));
            try{check(c.entered.await(3,TimeUnit.SECONDS));check(s.tryReadInto(new byte[8])==-1);s.close();check(!s.retire(h));}finally{c.release.countDown();}
            try{f.get(3,TimeUnit.SECONDS);throw new AssertionError("late read delivered");}catch(ExecutionException e){check(e.getCause() instanceof IOException);}
            check(s.retire(h));
        }
    }
    public static void main(String[] args) throws Exception {
        for(int i=0;i<100;i++){
            valid();invalid(new byte[]{0,0,0,0});invalid(new byte[]{0,0,0,9});invalid(new byte[]{0,16,0,1});invalid(new byte[]{-1,-1,-1,-1});invalid(new byte[]{0});invalid(new byte[]{0,0,0,3,1});held(false);held(true);
        }
        System.out.println("900 inbound scenarios PASS");
    }
}
