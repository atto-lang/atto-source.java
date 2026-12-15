import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Candidate immutable transaction identity, HOST ONLY. Trusted provider receipts,
 * not signature verification, Raft or resource mutation authorization. */
public final class TransactionBindingReference {
    public record Participant(byte[] id, long epoch, byte[] intent) {
        public Participant {
            if (!validId(id) || epoch == 0 || intent == null || intent.length != 32)
                throw new IllegalArgumentException("participant");
            id=id.clone(); intent=intent.clone();
        }
        @Override public byte[] id(){return id.clone();}
        @Override public byte[] intent(){return intent.clone();}
    }
    private static boolean validId(byte[] id){
        return id!=null && id.length==16 && !Arrays.equals(id,new byte[16]);
    }
    private static MessageDigest sha(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static List<Participant> canonical(List<Participant> input){
        if(input==null||input.isEmpty()||input.size()>32)throw new IllegalArgumentException("size");
        List<Participant> sorted=new ArrayList<>(input);
        sorted.sort((a,b)->Arrays.compareUnsigned(a.id,b.id));
        for(int i=1;i<sorted.size();i++)
            if(Arrays.equals(sorted.get(i-1).id,sorted.get(i).id))throw new IllegalArgumentException("duplicate id");
        return List.copyOf(sorted);
    }
    public static byte[] plan(byte[] domain, byte[] tenant, byte[] tx, List<Participant> input){
        if(!validId(domain)||!validId(tenant)||!validId(tx))throw new IllegalArgumentException("scope");
        List<Participant> parts=canonical(input);
        MessageDigest h=sha();
        h.update("atto-tx-plan-v1\0".getBytes(StandardCharsets.US_ASCII));
        h.update(domain);h.update(tenant);h.update(tx);h.update((byte)parts.size());
        for(Participant p:parts){h.update(p.id);h.update(ByteBuffer.allocate(8).putLong(p.epoch).array());h.update(p.intent);}
        return h.digest();
    }
    public static byte[] decision(byte[] plan, boolean commit){
        if(plan==null||plan.length!=32)throw new IllegalArgumentException("digest");
        MessageDigest h=sha();h.update("atto-tx-decision-v1\0".getBytes(StandardCharsets.US_ASCII));
        h.update(plan);h.update((byte)(commit?1:2));return h.digest();
    }
    public record Prepared(byte[] planDigest, Participant participant) {
        public Prepared { if(planDigest==null||planDigest.length!=32||participant==null)throw new IllegalArgumentException("receipt"); planDigest=planDigest.clone(); }
        @Override public byte[] planDigest(){return planDigest.clone();}
    }
    private static List<Prepared> receipts(byte[] digest,List<Participant> parts){return parts.stream().map(p->new Prepared(digest,p)).toList();}
    public static boolean complete(byte[] digest,List<Participant> plan,List<Prepared> trusted){
        if(trusted==null||plan.size()!=trusted.size())return false;
        try{
            if(digest==null||digest.length!=32||trusted.stream().anyMatch(r->r==null||!Arrays.equals(r.planDigest,digest)))return false;
            List<Participant> a=canonical(plan),b=canonical(trusted.stream().map(Prepared::participant).toList());
            for(int i=0;i<a.size();i++){
                Participant x=a.get(i),y=b.get(i);
                if(!Arrays.equals(x.id,y.id)||x.epoch!=y.epoch||!Arrays.equals(x.intent,y.intent))return false;
            }
            return true;
        }catch(IllegalArgumentException e){return false;}
    }
    private static byte[] bytes(int n,int v){byte[] b=new byte[n];Arrays.fill(b,(byte)v);return b;}
    private static void require(boolean yes){if(!yes)throw new AssertionError("transaction binding");}
    private static void reject(Runnable f){try{f.run();}catch(IllegalArgumentException e){return;}throw new AssertionError("accepted invalid input");}
    public static void main(String[] args){
        List<Participant> p=List.of(new Participant(bytes(16,1),1,bytes(32,11)),
          new Participant(bytes(16,2),(1L<<53)+1,bytes(32,12)),new Participant(bytes(16,3),-1,bytes(32,13)));
        byte[] domain=bytes(16,1),tenant=bytes(16,2),tx=bytes(16,3),h=plan(domain,tenant,tx,p);
        HexFormat hex=HexFormat.of();
        require(hex.formatHex(h).equals("a9dc0d8a7463981817c6c1a8a82dd9c0f3640c02d3ab33fe6aa8c83f6534ecb2"));
        require(hex.formatHex(decision(h,true)).equals("6be96314ee73f01db5dab9a80ce3e01fda51d1866e7591f4a07eb530a3adfd1d"));
        require(hex.formatHex(decision(h,false)).equals("99ba34bb2057b86135ec71e402405495134979933f0ff6628e53b914c358fca2"));
        for(int mask=0;mask<8;mask++){
            List<Participant> selected=new ArrayList<>();
            for(int i=0;i<3;i++)if((mask&(1<<i))!=0)selected.add(p.get(i));
            require(complete(h,p,receipts(h,selected))==(mask==7));
        }
        require(Arrays.equals(h,plan(domain,tenant,tx,List.of(p.get(2),p.get(0),p.get(1)))));
        require(!Arrays.equals(h,plan(domain,bytes(16,4),tx,p)));
        require(!Arrays.equals(h,plan(domain,tenant,bytes(16,4),p)));
        require(!Arrays.equals(h,plan(bytes(16,4),tenant,tx,p)));
        require(!complete(h,p,receipts(h,List.of(p.get(0),p.get(0),p.get(2)))));
        require(!complete(h,p,receipts(h,List.of(p.get(0),new Participant(bytes(16,2),1L<<53,bytes(32,12)),p.get(2)))));
        require(!complete(h,p,receipts(plan(domain,tenant,bytes(16,4),p),p)));
        reject(()->plan(domain,tenant,tx,List.of(p.get(0),p.get(0))));
        reject(()->plan(domain,tenant,tx,List.of()));
        reject(()->new Participant(bytes(16,1),0,bytes(32,11)));
        byte[] exposed=p.get(0).id();exposed[0]=99;
        require(Arrays.equals(h,plan(domain,tenant,tx,p)));
        System.out.println("THEATRE_TX_BINDING_HOST_PASS "+hex.formatHex(h)+" prepare_subsets=8 guest_atto=0");
    }
}
