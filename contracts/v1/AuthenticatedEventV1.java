import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Standalone Java host wire oracle; no production key lifecycle or guest bindings. */
public final class AuthenticatedEventV1 {
    private static final byte[] DOMAIN = "atto.auth.event.v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int LENGTH = DOMAIN.length + 56;
    record Event(long issuer,long tenant,long generation,long cursor,long kind,long subject,long version) {}
    static byte[] encode(Event e) {
        if (e==null || Long.compareUnsigned(e.kind(),3)>0) throw new IllegalArgumentException("scope");
        return ByteBuffer.allocate(LENGTH).put(DOMAIN).putLong(e.issuer()).putLong(e.tenant())
            .putLong(e.generation()).putLong(e.cursor()).putLong(e.kind()).putLong(e.subject()).putLong(e.version()).array();
    }
    static byte[] sign(byte[] key,byte[] bytes) throws GeneralSecurityException {
        if (key==null || key.length!=32) throw new IllegalArgumentException("key length");
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key,"HmacSHA256"));
        return mac.doFinal(bytes);
    }
    static Event verify(byte[] key,byte[] bytes,byte[] tag,long issuer,long tenant) throws GeneralSecurityException {
        if (key==null || key.length!=32 || bytes==null || bytes.length!=LENGTH || tag==null || tag.length!=32) return null;
        // Decode only the same immutable snapshot that was authenticated.
        byte[] frame=bytes.clone(), received=tag.clone();
        if (!Arrays.equals(DOMAIN,Arrays.copyOf(frame,DOMAIN.length)) || !MessageDigest.isEqual(sign(key,frame),received)) return null;
        ByteBuffer b=ByteBuffer.wrap(frame);b.position(DOMAIN.length);
        Event e=new Event(b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong());
        return e.issuer()==issuer && e.tenant()==tenant && Long.compareUnsigned(e.kind(),3)<=0 ? e : null;
    }
    static void require(boolean condition) {if (!condition) throw new AssertionError("wire parity");}
    public static void main(String[] args) throws GeneralSecurityException {
        byte[] key=new byte[32];Arrays.fill(key,(byte)0x42);
        Event e=new Event(1,2,3,4,0,5,-1L);
        byte[] frame=encode(e), tag=sign(key,frame);
        require(HexFormat.of().formatHex(tag).equals("ed3943d8299b5c5976880213df1de1253e493fbef62441a8c3fb3d6cea5b6f46"));
        require(e.equals(verify(key,frame,tag,1,2)));
        require(verify(key,frame,tag,1,3)==null);
        require(verify(key,frame,tag,2,2)==null);
        require(verify(new byte[32],frame,tag,1,2)==null);
        require(verify(key,frame,Arrays.copyOf(tag,31),1,2)==null);
        require(verify(key,Arrays.copyOf(frame,frame.length+1),tag,1,2)==null);
        int mutations=0;
        for(int i=0;i<frame.length;i++) for(int bit=0;bit<8;bit++) {
            byte[] copy=frame.clone();copy[i]^=(byte)(1<<bit);
            require(verify(key,copy,tag,1,2)==null);mutations++;
        }
        for(int i=0;i<tag.length;i++) for(int bit=0;bit<8;bit++) {
            byte[] copy=tag.clone();copy[i]^=(byte)(1<<bit);
            require(verify(key,frame,copy,1,2)==null);mutations++;
        }
        for(long kind:new long[]{4,-1}) {
            try {encode(new Event(1,2,3,4,kind,5,6));throw new AssertionError("invalid scope accepted");}
            catch(IllegalArgumentException expected) { /* rejected */ }
        }
        require(mutations==856);
        System.out.println("JAVA_AUTH_WIRE_PASS mutations="+mutations);
    }
}
