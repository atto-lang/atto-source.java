package dev.oreslang.runtime;
import java.net.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static dev.oreslang.runtime.ProxyStreamCreditLedgerV1.Direction.*;
public final class ProxyAckAuthHarness {
 static void check(boolean b){if(!b)throw new AssertionError();}
 static byte[] sid(int n){byte[] b=new byte[16];b[0]=(byte)n;return b;}
 static byte[] key(int n){byte[] b=new byte[32];b[0]=(byte)n;return b;}
 static byte[] env(byte[] sid,byte[] key,int d,long id,long inc,long off)throws Exception{
  byte[] b=new byte[81];ByteBuffer.wrap(b).put(new byte[]{65,84,84,79,65,67,75,49}).put(sid).put((byte)d).putLong(id).putLong(inc).putLong(off);
  Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));m.update(b,0,49);System.arraycopy(m.doFinal(),0,b,49,32);return b;
 }
 static void run()throws Exception{
  try(var server=new ServerSocket(0,1,InetAddress.getLoopbackAddress());var socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort());var peer=server.accept()){
   peer.setSoTimeout(3000);var s=new ProxyFramedSessionV1(socket,2,8);byte[] id=sid(1), secret=key(2);check(s.enableAckAuth(id,secret)&&!s.enableAckAuth(id,secret));id[0]=9;secret[0]=9;
   check(s.open(FORWARD,1,8)==null);var h=s.openAuthenticated(FORWARD,1,8,1);var j=s.openAuthenticated(REVERSE,1,8,2);check(h!=null&&j!=null&&s.openAuthenticated(REVERSE,2,1,1)==null);
   byte[] good=env(sid(1),key(2),0,1,1,3);check(!s.ackEnvelope(good)&&!s.ack(h,0));check(s.trySend(h,new byte[]{1,2,3})==ProxyFramedSessionV1.Send.SENT);
   var in=new DataInputStream(peer.getInputStream());check(in.readInt()==3&&Arrays.equals(in.readNBytes(3),new byte[]{1,2,3}));
   for(int i=0;i<good.length;i++)for(int k=0;k<8;k++){byte[] m=good.clone();m[i]^=(byte)(1<<k);check(!s.ackEnvelope(m));}
   for(int i=0;i<good.length;i++)check(!s.ackEnvelope(Arrays.copyOf(good,i)));check(!s.ackEnvelope(Arrays.copyOf(good,82)));
   for(byte[] b:new byte[][]{env(sid(9),key(2),0,1,1,3),env(sid(1),key(9),0,1,1,3),env(sid(1),key(2),1,1,1,3),env(sid(1),key(2),0,1,2,3),env(sid(1),key(2),0,2,1,3),env(sid(1),key(2),0,1,1,4),env(sid(1),key(2),0,1,1,-1L)})check(!s.ackEnvelope(b));
   check(s.snapshot().logical()==3&&s.snapshot().physical()==0);var out=new DataOutputStream(peer.getOutputStream());out.writeInt(good.length);out.write(good);byte[] received=new byte[81];check(s.tryReadInto(received)==81);check(s.ackEnvelope(received)&&s.ackEnvelope(good)&&!s.ackEnvelope(env(sid(1),key(2),0,1,1,2)));check(s.snapshot().logical()==0);s.close();check(!s.ackEnvelope(good)&&s.retire(h)&&s.retire(j));
  }
 }
 static final class HeldWrite extends Socket {
  final CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1); int writes;
  @Override public OutputStream getOutputStream(){return new OutputStream(){
   @Override public void write(int b){throw new AssertionError();}
   @Override public void write(byte[] b)throws IOException{if(++writes==2){entered.countDown();try{if(!release.await(3,TimeUnit.SECONDS))throw new IOException("timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}}}
  };}
  @Override public synchronized void close(){}
 }
 static void held()throws Exception{
  var socket=new HeldWrite();var s=new ProxyFramedSessionV1(socket,1,8);check(s.enableAckAuth(sid(1),key(2)));var h=s.openAuthenticated(FORWARD,1,8,1);byte[] good=env(sid(1),key(2),0,1,1,3);
  try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
   var f=pool.submit(()->s.trySend(h,new byte[]{1,2,3}));try{check(socket.entered.await(3,TimeUnit.SECONDS));check(!s.ackEnvelope(good));}finally{socket.release.countDown();}check(f.get(3,TimeUnit.SECONDS)==ProxyFramedSessionV1.Send.SENT);check(s.ackEnvelope(good));s.close();check(s.retire(h));
  }
 }
 public static void main(String[] args)throws Exception{for(int i=0;i<100;i++){run();held();}System.out.println("100 sessions PASS; 648 single-bit mutations + 89 malformed/binding controls per session");check(HexFormat.of().formatHex(env(sid(1),key(2),0,1,1,3)).equals("4154544f41434b3101000000000000000000000000000000000000000000000001000000000000000100000000000000037d70ca4409b849b21ed9faebb80c31e96c127c393b21d7e44d46c11271573afa"));}
}
