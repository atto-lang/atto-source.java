import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Wire and admission predicate reference, not transactional storage. */
public final class CumulativeAckV1 {
    private static final byte[] DOMAIN="atto.outbox.ack-prefix.v1\0".getBytes(StandardCharsets.US_ASCII);
    record Ack(long sender,long recipient,long tenant,long revision,long target) {}
    static byte[] frame(Ack a,byte[] stream){if(stream==null||stream.length!=32)throw new IllegalArgumentException("stream");return ByteBuffer.allocate(DOMAIN.length+72).put(DOMAIN).put(stream).putLong(a.sender()).putLong(a.recipient()).putLong(a.tenant()).putLong(a.revision()).putLong(a.target()).array();}
    static byte[] sign(byte[] key,byte[] b) throws GeneralSecurityException {if(key.length!=32)throw new IllegalArgumentException("key");Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(b);}
    static boolean verify(Ack expected,byte[] stream,byte[] key,byte[] bytes,byte[] tag) throws GeneralSecurityException {if(expected==null||stream==null||stream.length!=32||key==null||key.length!=32||bytes==null||bytes.length!=DOMAIN.length+72||tag==null||tag.length!=32)return false;byte[] b=bytes.clone(),t=tag.clone();return MessageDigest.isEqual(frame(expected,stream),b)&&MessageDigest.isEqual(sign(key,b),t);}
    static String decision(long high,long retired,long target){if(Long.compareUnsigned(retired,high)>0||target==0||Long.compareUnsigned(target,high)>0)return "DENIED";return Long.compareUnsigned(target,retired)<=0?"RETIRED":"ADVANCED";}
    private static void require(boolean b){if(!b)throw new AssertionError("ack parity");}
    public static void main(String[] args) throws GeneralSecurityException {byte[] key=new byte[32],stream=new byte[32];Arrays.fill(key,(byte)0x73);Arrays.fill(stream,(byte)0x19);Ack a=new Ack(1,2,3,4,2);byte[] b=frame(a,stream),t=sign(key,b);require(HexFormat.of().formatHex(t).equals("e666710cee7fbd326ade251706027199607069c1b790662b041cceac35a2081b"));require(verify(a,stream,key,b,t));int tamper=0,cases=0;for(int i=0;i<b.length;i++)for(int j=0;j<8;j++){byte[] m=b.clone();m[i]^=(byte)(1<<j);require(!verify(a,stream,key,m,t));tamper++;}for(int i=0;i<t.length;i++)for(int j=0;j<8;j++){byte[] m=t.clone();m[i]^=(byte)(1<<j);require(!verify(a,stream,key,b,m));tamper++;}for(long r=0;r<=4;r++)for(long n=0;n<=5;n++){require(decision(4,r,n).equals(n==0||n>4?"DENIED":n<=r?"RETIRED":"ADVANCED"));cases++;}require(decision(-1L,-2L,-1L).equals("ADVANCED"));require(decision(-1L,-1L,-1L).equals("RETIRED"));require(!verify(a,new byte[32],key,b,t));require(!verify(a,stream,new byte[32],b,t));require(!verify(new Ack(1,2,3,5,2),stream,key,b,t));require(tamper==1040&&cases==30);System.out.println("JAVA_ACK_PASS tamper="+tamper+" cases="+cases);}
}
