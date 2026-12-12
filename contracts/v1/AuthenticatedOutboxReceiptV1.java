import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Host wire oracle; receipt signer must have committed the recipient effect. */
public final class AuthenticatedOutboxReceiptV1 {
    private static final byte[] DOMAIN="atto.outbox.receipt.v1\0".getBytes(StandardCharsets.US_ASCII);
    record Context(long sender,long recipient,long tenant,long revision) {}
    private static boolean size(byte[] b,int n){return b!=null&&b.length==n;}
    static byte[] encode(Context c,byte[] id,byte[] digest){
        if(c==null||!size(id,32)||!size(digest,32))throw new IllegalArgumentException("receipt");
        return ByteBuffer.allocate(DOMAIN.length+96).put(DOMAIN).putLong(c.sender()).putLong(c.recipient()).putLong(c.tenant()).putLong(c.revision()).put(id).put(digest).array();
    }
    static byte[] sign(byte[] key,byte[] frame) throws GeneralSecurityException {
        if(!size(key,32))throw new IllegalArgumentException("key");
        Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(frame);
    }
    static boolean verify(Context c,byte[] key,byte[] frame,byte[] tag,byte[] id,byte[] digest) throws GeneralSecurityException {
        if(c==null||!size(key,32)||!size(frame,DOMAIN.length+96)||!size(tag,32)||!size(id,32)||!size(digest,32))return false;
        byte[] b=frame.clone(),t=tag.clone(),expected=encode(c,id,digest);
        return MessageDigest.isEqual(expected,b)&&MessageDigest.isEqual(sign(key,b),t);
    }
    private static void require(boolean b){if(!b)throw new AssertionError("receipt parity");}
    public static void main(String[] args) throws GeneralSecurityException {
        byte[] key=new byte[32],id=new byte[32];Arrays.fill(key,(byte)0x42);Arrays.fill(id,(byte)1);
        byte[] digest=MessageDigest.getInstance("SHA-256").digest("effect".getBytes(StandardCharsets.US_ASCII));
        Context c=new Context(1,2,3,4);byte[] f=encode(c,id,digest),t=sign(key,f);
        require(HexFormat.of().formatHex(t).equals("659f78abbd82d956da7a0ce9831e0bcd561636c70c412f24c4ffe2b5e3db8160"));
        require(verify(c,key,f,t,id,digest));int tamper=0,bounds=0;
        for(int i=0;i<f.length;i++)for(int bit=0;bit<8;bit++){byte[] m=f.clone();m[i]^=(byte)(1<<bit);require(!verify(c,key,m,t,id,digest));tamper++;}
        for(int i=0;i<t.length;i++)for(int bit=0;bit<8;bit++){byte[] m=t.clone();m[i]^=(byte)(1<<bit);require(!verify(c,key,f,m,id,digest));tamper++;}
        for(long a:new long[]{0,1,Long.MAX_VALUE,Long.MIN_VALUE,-1L})for(long b:new long[]{0,1,Long.MAX_VALUE,Long.MIN_VALUE,-1L}){
            Context x=new Context(a,b,a,b);byte[] p=encode(x,id,digest),q=sign(key,p);require(verify(x,key,p,q,id,digest));require(!verify(x,key,Arrays.copyOf(p,p.length-1),q,id,digest));require(!verify(x,key,p,Arrays.copyOf(q,q.length-1),id,digest));bounds++;
        }
        for(Context x:new Context[]{new Context(2,2,3,4),new Context(1,3,3,4),new Context(1,2,4,4),new Context(1,2,3,5)})require(!verify(x,key,f,t,id,digest));
        require(!verify(c,new byte[32],f,t,id,digest));require(!verify(c,key,f,t,new byte[32],digest));require(!verify(c,key,f,t,id,new byte[32]));
        require(tamper==1208&&bounds==25);System.out.println("JAVA_RECEIPT_PASS tamper="+tamper+" bounds="+bounds);
    }
}
