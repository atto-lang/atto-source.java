import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Standalone host oracle; trusted adapter owns snapshot and restart provenance. */
public final class AuthenticatedCertificateV1 {
    static final byte[] DOMAIN="atto.auth.cert.v1\0".getBytes(StandardCharsets.US_ASCII);
    static final int LEN=DOMAIN.length+64;
    record Cert(long issuer,long tenant,long generation,long cursor,long revision,long issued,long expires,long coverage) {}
    static byte[] encode(Cert c) {
        return ByteBuffer.allocate(LEN).put(DOMAIN).putLong(c.issuer()).putLong(c.tenant()).putLong(c.generation()).putLong(c.cursor()).putLong(c.revision()).putLong(c.issued()).putLong(c.expires()).putLong(c.coverage()).array();
    }
    static byte[] sign(byte[] k,byte[] b) throws GeneralSecurityException {
        Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(k,"HmacSHA256"));return m.doFinal(b);
    }
    static boolean lt(long a,long b){return Long.compareUnsigned(a,b)<0;}
    static final class State {
        final byte[] key;
        long lastNow=10, minIssued=10;
        boolean ready=true, complete=true, anchored=true, clockTrusted=true;
        State(byte[] k){key=k.clone();}
        synchronized boolean eligible(byte[] bytes,byte[] tag,long now) throws GeneralSecurityException {
            if(!clockTrusted||lt(now,lastNow)){ready=false;return false;}
            lastNow=now;
            if(!ready||!complete||!anchored||bytes==null||tag==null||bytes.length!=LEN||tag.length!=32)return false;
            byte[] frame=bytes.clone(),t=tag.clone();
            if(!Arrays.equals(DOMAIN,Arrays.copyOf(frame,DOMAIN.length))||!MessageDigest.isEqual(sign(key,frame),t))return false;
            ByteBuffer b=ByteBuffer.wrap(frame);b.position(DOMAIN.length);
            Cert c=new Cert(b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong());
            return c.issuer()==1&&c.tenant()==2&&c.generation()==3&&c.cursor()==4&&c.revision()==5&&c.coverage()==15&&!lt(c.issued(),minIssued)&&!lt(now,c.issued())&&lt(now,c.expires())&&!lt(5,c.expires()-c.issued());
        }
    }
    static void require(boolean b){if(!b)throw new AssertionError("certificate parity");}
    public static void main(String[] args) throws GeneralSecurityException {
        byte[] key=new byte[32];Arrays.fill(key,(byte)0x42);
        Cert c=new Cert(1,2,3,4,5,10,15,15);byte[] frame=encode(c),tag=sign(key,frame);
        require(HexFormat.of().formatHex(tag).equals("029db60ea13298ab522e7832ab3eed2f30b0d964ffb0dcff1d85db9600edc3ed"));
        require(new State(key).eligible(frame,tag,12));
        int cases=0,accepted=0,mutations=0;
        for(long i=8;i<=16;i++)for(long e=8;e<=22;e++)for(long n=8;n<=22;n++){
            byte[] f=encode(new Cert(1,2,3,4,5,i,e,15));boolean result=new State(key).eligible(f,sign(key,f),n);
            require(result==(i>=10&&n>=i&&n<e&&e-i<=5));cases++;if(result)accepted++;
        }
        for(int i=0;i<frame.length;i++)for(int bit=0;bit<8;bit++){byte[] m=frame.clone();m[i]^=(byte)(1<<bit);require(!new State(key).eligible(m,tag,12));mutations++;}
        for(int i=0;i<tag.length;i++)for(int bit=0;bit<8;bit++){byte[] m=tag.clone();m[i]^=(byte)(1<<bit);require(!new State(key).eligible(frame,m,12));mutations++;}
        State s=new State(key);require(s.eligible(frame,tag,13));require(!s.eligible(frame,tag,12));require(!s.eligible(frame,tag,14));
        s=new State(key);s.anchored=false;require(!s.eligible(frame,tag,12));
        s=new State(key);s.minIssued=11;require(!s.eligible(frame,tag,12));
        s=new State(key);s.lastNow=-1L;s.minIssued=-1L;byte[] high=encode(new Cert(1,2,3,4,5,-1L,-1L,15));require(!s.eligible(high,sign(key,high),-1L));
        require(cases==2025&&accepted==105&&mutations==912);
        System.out.println("JAVA_CERT_PASS cases="+cases+" accepted="+accepted+" mutations="+mutations);
    }
}
