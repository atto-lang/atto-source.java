import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Wire parity only: recipient transaction and routing provenance are host responsibilities. */
public final class AuthenticatedDeliveryV1 {
    private static final byte[] DOMAIN="atto.outbox.delivery.v1\0".getBytes(StandardCharsets.US_ASCII);
    record Context(long sender,long recipient,long tenant,long revision) {}
    static byte[] hash(byte[] p) throws GeneralSecurityException {return MessageDigest.getInstance("SHA-256").digest(p);}
    static byte[] sign(byte[] k,byte[] f) throws GeneralSecurityException {if(k==null||k.length!=32)throw new IllegalArgumentException("key");Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(k,"HmacSHA256"));return m.doFinal(f);}
    static byte[] encode(Context c,byte[] id,byte[] p) throws GeneralSecurityException {
        if(c==null||id==null||id.length!=32||p==null||p.length==0||p.length>4096)throw new IllegalArgumentException("delivery");
        return ByteBuffer.allocate(DOMAIN.length+100+p.length).put(DOMAIN).putLong(c.sender()).putLong(c.recipient()).putLong(c.tenant()).putLong(c.revision()).put(id).put(hash(p)).putInt(p.length).put(p).array();
    }
    static boolean verify(Context c,byte[] k,byte[] f,byte[] t) throws GeneralSecurityException {
        if(c==null||k==null||k.length!=32||f==null||f.length<DOMAIN.length+101||f.length>DOMAIN.length+4196||t==null||t.length!=32)return false;
        byte[] b=f.clone(),tag=t.clone();int o=DOMAIN.length;
        if(!MessageDigest.isEqual(sign(k,b),tag)||!Arrays.equals(DOMAIN,Arrays.copyOf(b,o)))return false;
        ByteBuffer r=ByteBuffer.wrap(b);r.position(o);
        if(r.getLong()!=c.sender()||r.getLong()!=c.recipient()||r.getLong()!=c.tenant()||r.getLong()!=c.revision())return false;
        return r.getInt(o+96)==b.length-o-100&&MessageDigest.isEqual(Arrays.copyOfRange(b,o+64,o+96),hash(Arrays.copyOfRange(b,o+100,b.length)));
    }
    static void require(boolean b){if(!b)throw new AssertionError("delivery parity");}
    public static void main(String[] args) throws GeneralSecurityException {
        byte[] k=new byte[32],id=new byte[32];Arrays.fill(k,(byte)0x42);Arrays.fill(id,(byte)1);
        Context c=new Context(1,2,3,4);byte[] f=encode(c,id,"effect".getBytes(StandardCharsets.US_ASCII)),t=sign(k,f);
        require(HexFormat.of().formatHex(t).equals("ce14745b42fc9431e69fcbb178e354d0ed0e38ccca1c3f71e055a3e9f67f2c6c"));require(verify(c,k,f,t));
        int mutations=0,bounds=0;
        for(int i=0;i<f.length;i++)for(int bit=0;bit<8;bit++){byte[] x=f.clone();x[i]^=(byte)(1<<bit);require(!verify(c,k,x,t));mutations++;}
        for(int i=0;i<t.length;i++)for(int bit=0;bit<8;bit++){byte[] x=t.clone();x[i]^=(byte)(1<<bit);require(!verify(c,k,f,x));mutations++;}
        long[] v={0,1,Long.MAX_VALUE,Long.MIN_VALUE,-1L};
        for(long a:v)for(long b:v)for(int n:new int[]{1,4096}){Context x=new Context(a,b,b,a);byte[] p=encode(x,id,new byte[n]);require(verify(x,k,p,sign(k,p)));bounds++;}
        for(Context x:new Context[]{new Context(9,2,3,4),new Context(1,9,3,4),new Context(1,2,9,4),new Context(1,2,3,9)})require(!verify(x,k,f,t));
        byte[] bad=f.clone();bad[DOMAIN.length+64]^=1;require(!verify(c,k,bad,sign(k,bad)));require(!verify(c,k,f,new byte[32]));
        require(mutations==1296&&bounds==50);System.out.println("JAVA_DELIVERY_PASS tamper="+mutations+" bounds="+bounds);
    }
}
