package dev.oreslang.runtime;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
public final class ProxySessionKeysHarness {
 static void check(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] args)throws Exception{
  var h=MessageDigest.getInstance("SHA-256");
  for(int i=0;i<256;i++){byte[] e=new byte[32],c=new byte[32];for(int j=0;j<32;j++){e[j]=(byte)(i+3*j);c[j]=(byte)(7*i+11*j+1);}var k=ProxySessionKeysV1.derive(e,c);h.update(k.session());h.update(k.initiatorAck());h.update(k.responderAck());c[0]^=1;var o=ProxySessionKeysV1.derive(e,c);check(!Arrays.equals(k.session(),o.session())&&!Arrays.equals(k.initiatorAck(),o.initiatorAck())&&!Arrays.equals(k.responderAck(),o.responderAck()));byte[] copy=k.initiatorAck();copy[0]^=1;check(!Arrays.equals(copy,k.initiatorAck()));}
  check(HexFormat.of().formatHex(h.digest()).equals("3cecec9b4cce4bbde73863756b06403f392354c19adb4a54978d96c32d919145"));
  byte[] nz=new byte[32];nz[0]=1;for(byte[][] pair:new byte[][][]{ {new byte[32],nz},{nz,new byte[32]},{new byte[31],nz},{nz,null}}){try{ProxySessionKeysV1.derive(pair[0],pair[1]);throw new AssertionError();}catch(IllegalArgumentException expected){}}
  System.out.println("256 canonical + 256 perturbed contexts PASS");
 }
}
