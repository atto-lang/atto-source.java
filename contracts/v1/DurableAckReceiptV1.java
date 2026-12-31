import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Wire/predicate oracle only; the sender must commit consumption before signing. */
public final class DurableAckReceiptV1 {
    private static final byte[] DOMAIN="atto.outbox.seq-result.v1\0".getBytes(StandardCharsets.US_ASCII);
    static byte[] frame(byte[] stream,long sender,long recipient,long tenant,long revision,long seq,byte[] digest){
        if(stream==null||stream.length!=32||digest==null||digest.length!=32)throw new IllegalArgumentException("length");
        return ByteBuffer.allocate(DOMAIN.length+104).put(DOMAIN).put(stream).putLong(sender).putLong(recipient).putLong(tenant).putLong(revision).putLong(seq).put(digest).array();
    }
    static byte[] sign(byte[] key,byte[] bytes) throws GeneralSecurityException {Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(bytes);}
    static boolean verify(byte[] expected,byte[] key,byte[] frame,byte[] tag) throws GeneralSecurityException {
        if(expected==null||expected.length!=DOMAIN.length+104||key==null||key.length!=32||frame==null||frame.length!=expected.length||tag==null||tag.length!=32)return false;
        byte[] b=frame.clone(),t=tag.clone();return MessageDigest.isEqual(expected,b)&&MessageDigest.isEqual(sign(key,b),t);
    }
    static boolean consecutive(long consumed,long seq){return consumed!=-1L&&seq!=0&&seq==consumed+1;}
    static void require(boolean b){if(!b)throw new AssertionError("durable ack parity");}
    public static void main(String[] args) throws GeneralSecurityException {
        byte[] stream=new byte[32],key=new byte[32],digest=new byte[32];Arrays.fill(stream,(byte)0x19);Arrays.fill(key,(byte)0x42);Arrays.fill(digest,(byte)1);
        byte[] b=frame(stream,1,2,3,4,1,digest),t=sign(key,b);require(HexFormat.of().formatHex(t).equals("f127be8836857265f0776769526c98e7d13a73f1a8b2387bc90486849b67bf35"));require(verify(b,key,b,t));int n=0,cases=0;
        for(int i=0;i<b.length;i++)for(int j=0;j<8;j++){byte[] x=b.clone();x[i]^=(byte)(1<<j);require(!verify(b,key,x,t));n++;}
        for(int i=0;i<t.length;i++)for(int j=0;j<8;j++){byte[] x=t.clone();x[i]^=(byte)(1<<j);require(!verify(b,key,b,x));n++;}
        for(long h=0;h<=4;h++)for(long s=0;s<=5;s++){require(consecutive(h,s)==(s==h+1));cases++;}
        require(consecutive(Long.MAX_VALUE,Long.MIN_VALUE));require(consecutive(-2L,-1L));require(!consecutive(-1L,0));require(n==1296&&cases==30);System.out.println("JAVA_DURABLE_ACK_PASS tamper="+n+" cases="+cases);
    }
}
