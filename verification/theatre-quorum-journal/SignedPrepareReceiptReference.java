import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Candidate host signature witness. Durable prepare before signing and
 * trusted key enrollment are external assumptions, not established by this code. */
public final class SignedPrepareReceiptReference {
    private static final HexFormat HEX=HexFormat.of();
    private static final String[][] VECTORS={{"8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c","7753074777750a67751bd2d8a70e20a3bf19a2ea2f8147e10387ffadc89952e1f7cdca373142445573a883b0e5093b15f583dbeb5899bfbf19383d5fc3d9fc05"},{"8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394","21d98602258ccc8f3c9b3ce16767d4f36bdf3473d5b233c69c4982b81cf44d5ad6df7adefdd48b87eea90ca9ea6daaccf280875d8e551d8eba84c52c60f8810d"},{"ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1","a94184fcb3cda40355d35d8aab1c8f1d0b4d3a7afe2e460fcd7f2abbbb3c68ed52fbe8cc352d0258bd28746201651f68a987a1d9e3a60c0acac9dd306bf98e04"}};
    private record Receipt(TransactionBindingReference.Prepared evidence,byte[] signature) {
        Receipt { signature=signature.clone(); }
        @Override public byte[] signature(){return signature.clone();}
    }
    private static byte[] fill(int n,int v){byte[] a=new byte[n];Arrays.fill(a,(byte)v);return a;}
    private static byte[] concat(byte[]... parts){
        int n=0;for(byte[] p:parts)n+=p.length;
        ByteBuffer b=ByteBuffer.allocate(n);for(byte[] p:parts)b.put(p);return b.array();
    }
    private static byte[] msg(byte[] h,TransactionBindingReference.Participant p){
        return concat("atto-tx-prepare-receipt-v1\0".getBytes(StandardCharsets.US_ASCII),h,p.id(),ByteBuffer.allocate(8).putLong(p.epoch()).array(),p.intent());
    }
    private static byte[] sign(PrivateKey key,byte[] message)throws GeneralSecurityException{
        Signature s=Signature.getInstance("Ed25519");s.initSign(key);s.update(message);return s.sign();
    }
    private record Identity(String id,long epoch) {}
    private static Identity identity(TransactionBindingReference.Participant p){
        return new Identity(HEX.formatHex(p.id()),p.epoch());
    }
    private static boolean admit(byte[] h,List<TransactionBindingReference.Participant> p,List<Receipt> receipts,Map<Identity,PublicKey> enrollment){
        if(enrollment.size()!=p.size()||!enrollment.keySet().equals(new HashSet<>(p.stream().map(SignedPrepareReceiptReference::identity).toList())))return false;
        var distinctKeys=new HashSet<String>();
        for(var key:enrollment.values())if(key==null||!distinctKeys.add(HEX.formatHex(key.getEncoded())))return false;
        if(!TransactionBindingReference.complete(h,p,receipts.stream().map(Receipt::evidence).toList()))return false;
        try{
            for(Receipt r:receipts){
                var part=r.evidence().participant();var key=enrollment.get(identity(part));
                if(key==null||r.signature().length!=64)return false;
                Signature s=Signature.getInstance("Ed25519");s.initVerify(key);s.update(msg(h,part));
                if(!s.verify(r.signature()))return false;
            }
            return true;
        }catch(GeneralSecurityException e){return false;}
    }
    private static void require(boolean ok){if(!ok)throw new AssertionError("signed prepare receipt");}
    public static void main(String[] args)throws GeneralSecurityException{
        var p=List.of(new TransactionBindingReference.Participant(fill(16,1),1,fill(32,11)),
          new TransactionBindingReference.Participant(fill(16,2),(1L<<53)+1,fill(32,12)),
          new TransactionBindingReference.Participant(fill(16,3),-1,fill(32,13)));
        byte[] h=TransactionBindingReference.plan(fill(16,1),fill(16,2),fill(16,3),p);
        var enrollment=new HashMap<Identity,PublicKey>();
        var privateKeys=new ArrayList<PrivateKey>();
        var rs=new ArrayList<Receipt>();
        KeyFactory factory=KeyFactory.getInstance("Ed25519");
        for(int i=0;i<3;i++){
            var key=factory.generatePrivate(new PKCS8EncodedKeySpec(concat(HEX.parseHex("302e020100300506032b657004220420"),fill(32,i+1))));
            var pub=factory.generatePublic(new X509EncodedKeySpec(concat(HEX.parseHex("302a300506032b6570032100"),HEX.parseHex(VECTORS[i][0]))));
            privateKeys.add(key);enrollment.put(identity(p.get(i)),pub);
            byte[] sig=sign(key,msg(h,p.get(i)));require(HEX.formatHex(sig).equals(VECTORS[i][1]));
            rs.add(new Receipt(new TransactionBindingReference.Prepared(h,p.get(i)),sig));
        }
        for(int mask=0;mask<8;mask++){
            var selected=new ArrayList<Receipt>();for(int i=0;i<3;i++)if((mask&(1<<i))!=0)selected.add(rs.get(i));
            require(admit(h,p,selected,enrollment)==(mask==7));
        }
        require(admit(h,p,List.of(rs.get(2),rs.get(0),rs.get(1)),enrollment));
        for(int i=0;i<512;i++){
            byte[] sig=rs.get(1).signature();sig[i/8]^=(byte)(1<<(i%8));
            var bad=new ArrayList<>(rs);bad.set(1,new Receipt(rs.get(1).evidence(),sig));
            require(!admit(h,p,bad,enrollment));
        }
        byte[] foreign=TransactionBindingReference.plan(fill(16,1),fill(16,2),fill(16,4),p);
        var replay=new ArrayList<Receipt>();for(int i=0;i<3;i++)replay.add(new Receipt(new TransactionBindingReference.Prepared(foreign,p.get(i)),rs.get(i).signature()));
        require(!admit(foreign,p,replay,enrollment));
        var newer=new ArrayList<>(p);newer.set(1,new TransactionBindingReference.Participant(p.get(1).id(),p.get(1).epoch()+1,p.get(1).intent()));
        byte[] newerPlan=TransactionBindingReference.plan(fill(16,1),fill(16,2),fill(16,3),newer);
        replay.clear();for(int i=0;i<3;i++)replay.add(new Receipt(new TransactionBindingReference.Prepared(newerPlan,newer.get(i)),rs.get(i).signature()));
        require(!admit(newerPlan,newer,replay,enrollment));
        var bad=new ArrayList<>(rs);bad.set(1,new Receipt(rs.get(1).evidence(),sign(privateKeys.get(0),msg(h,p.get(1)))));
        require(!admit(h,p,bad,enrollment));
        bad.set(1,new Receipt(rs.get(1).evidence(),new byte[63]));require(!admit(h,p,bad,enrollment));
        require(!admit(h,p,List.of(rs.get(0),rs.get(0),rs.get(2)),enrollment));
        // Valid old-epoch signatures must fail under a newer-only enrollment,
        // even when the key bytes are unchanged.
        var newerOnly=new HashMap<>(enrollment);
        var historical=newerOnly.remove(identity(p.get(1)));
        newerOnly.put(identity(newer.get(1)),historical);
        require(!admit(h,p,rs,newerOnly));
        // Even correctly signed new-plan receipts cannot use the old enrollment.
        replay.clear();
        for(int i=0;i<3;i++)replay.add(new Receipt(new TransactionBindingReference.Prepared(newerPlan,newer.get(i)),sign(privateKeys.get(i),msg(newerPlan,newer.get(i)))));
        require(!admit(newerPlan,newer,replay,enrollment));
        require(admit(newerPlan,newer,replay,newerOnly));
        var aliases=new HashMap<>(enrollment);aliases.put(identity(p.get(1)),aliases.get(identity(p.get(0))));
        var aliasReceipts=new ArrayList<>(rs);
        aliasReceipts.set(1,new Receipt(rs.get(1).evidence(),sign(privateKeys.get(0),msg(h,p.get(1)))));
        require(!admit(h,p,aliasReceipts,aliases));
        var extra=new HashMap<>(enrollment);extra.put(identity(newer.get(1)),historical);
        require(!admit(h,p,rs,extra));
        enrollment.remove(identity(p.get(1)));require(!admit(h,p,rs,enrollment));
        System.out.println("JAVA_EXACT_ENROLLMENT_PASS historical_epoch=1 new_epoch=1 aliased_key=1 extra_key=1 guest_atto=0");
        System.out.println("JAVA_SIGNED_PREPARE_PASS goldens=3 subsets=8 bitflips=512 guest_atto=0");
    }
}
