// Host-only wire witness for the JS settled-outbox fixture, not guest lowering.
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;

public final class SettledPublicationReference {
    private static final HexFormat HEX=HexFormat.of();
    private static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static byte[] fill(int n,int v){byte[] b=new byte[n];Arrays.fill(b,(byte)v);return b;}
    private static byte[] cat(byte[]... parts){var b=new ByteArrayOutputStream();for(var p:parts)b.writeBytes(p);return b.toByteArray();}
    private static byte[] hash(byte[] b)throws Exception{return MessageDigest.getInstance("SHA-256").digest(b);}
    private static byte[] sign(int seed,byte[] msg)throws Exception{
        var k=KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(cat(HEX.parseHex("302e020100300506032b657004220420"),fill(32,seed))));
        var s=Signature.getInstance("Ed25519");s.initSign(k);s.update(msg);return s.sign();
    }
    private static boolean verify(String pub,byte[] msg,byte[] sig)throws Exception{
        if(sig.length!=64)return false;
        var k=KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(cat(HEX.parseHex("302a300506032b6570032100"),HEX.parseHex(pub))));
        var s=Signature.getInstance("Ed25519");s.initVerify(k);s.update(msg);
        try{return s.verify(sig);}catch(java.security.SignatureException e){return false;}
    }
    private static final String[] KEYS={"8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c","8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394","ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1"};
    private static final String PUBLISHER="fd1724385aa0c75b64fb78cd602fa1d991fdebf76b13c58ed702eac835e9f618";
    private record Scope(byte[] plan,byte[] event,byte[] digest){}
    private static byte[] settlement(Scope s,int i){return cat(bytes("atto-fixture-settled-v1\0"),s.plan,s.event,s.digest,fill(16,i),ByteBuffer.allocate(8).putLong(9007199254740993L).array());}
    private static byte[] publication(Scope s,byte[] proof)throws Exception{return cat(bytes("atto-fixture-publication-v1\0"),s.plan,s.event,s.digest,hash(proof));}
    private static boolean admit(Scope s,byte[] proof,byte[] sig)throws Exception{
        if(proof.length!=192||sig.length!=64)return false;
        for(int i=0;i<3;i++)if(!verify(KEYS[i],settlement(s,i+1),Arrays.copyOfRange(proof,i*64,(i+1)*64)))return false;
        return verify(PUBLISHER,publication(s,proof),sig);
    }
    private static void require(boolean ok){if(!ok)throw new AssertionError("settlement publication mismatch");}
    public static void main(String[] args)throws Exception{
        byte[] plan=hash(bytes("fixture committed plan"));
        var s=new Scope(plan,hash(cat(bytes("atto-fixture-event-v1\0"),plan)),hash(bytes("committed transfer")));
        byte[] proof=cat(sign(1,settlement(s,1)),sign(2,settlement(s,2)),sign(3,settlement(s,3)));
        byte[] sig=sign(9,publication(s,proof));
        require(HEX.formatHex(hash(cat(proof,sig))).equals("cb846483173fb41f6477f93d9555a0776927dd60a21460c5ccdc6ec70c4447cb"));
        require(admit(s,proof,sig));
        for(int bit=0;bit<512;bit++){
            byte[] bad=sig.clone();bad[bit/8]^=(byte)(1<<(bit%8));require(!admit(s,proof,bad));
            for(int part=0;part<3;part++){
                bad=proof.clone();bad[part*64+bit/8]^=(byte)(1<<(bit%8));require(!admit(s,bad,sign(9,publication(s,bad))));
            }
        }
        require(!admit(s,proof,sign(1,publication(s,proof))));
        require(!admit(s,Arrays.copyOf(proof,128),sig));
        byte[] duplicate=proof.clone();System.arraycopy(proof,0,duplicate,64,64);require(!admit(s,duplicate,sign(9,publication(s,duplicate))));
        for(var foreign: new Scope[]{new Scope(hash(bytes("wrong plan")),s.event,s.digest),new Scope(s.plan,hash(bytes("wrong event")),s.digest),new Scope(s.plan,s.event,hash(bytes("wrong payload")))}){
            require(!admit(foreign,proof,sign(9,publication(foreign,proof))));
        }
        require(admit(s,proof,sig));
        System.out.println("JAVA_SETTLED_PUBLICATION_PASS golden=1 bitflips=2048 duplicate=1 wrong_scope=3 wrong_key=1 guest_atto=0");
    }
}
