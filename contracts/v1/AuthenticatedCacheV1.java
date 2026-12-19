import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

/** Host adapter only. Trusted partition, key, snapshot and clock provenance supplied by host.
 *  All state transitions serialize under this object's monitor. No guest API. */
public final class AuthenticatedCacheV1 {
    private static final byte[] DOMAIN="atto.auth.cert.v1\0".getBytes(StandardCharsets.US_ASCII);
    private final SparseAuthInvalidationHostV1 cache;
    private final byte[] key;
    private final long issuer, tenant, revision, minIssued, maxTtl;
    private boolean anchored;
    AuthenticatedCacheV1(byte[] key,long issuer,long tenant,long gen,long cursor,long revision,long minIssued,long maxTtl,int capacity,boolean trustedEmptySnapshot) {
        if(key==null||key.length!=32)throw new IllegalArgumentException("key length");
        this.key=key.clone();this.issuer=issuer;this.tenant=tenant;this.revision=revision;this.minIssued=minIssued;this.maxTtl=maxTtl;
        anchored=trustedEmptySnapshot;
        cache=new SparseAuthInvalidationHostV1(gen,cursor,capacity,List.of(),anchored);
    }
    synchronized boolean apply(byte[] bytes,byte[] tag) throws GeneralSecurityException {
        if(!anchored)return false;
        try {
            var e=AuthenticatedEventV1.verify(key,bytes,tag,issuer,tenant);
            if(e==null||(e.kind()==2&&e.subject()!=tenant)){anchored=false;return false;}
            var k=SparseAuthInvalidationHostV1.Kind.values()[(int)e.kind()];
            boolean ok=cache.apply(e.generation(),e.cursor(),new SparseAuthInvalidationHostV1.Key(k,e.subject()),e.version(),true);
            if(!ok)anchored=false;
            return ok;
        } catch(GeneralSecurityException|RuntimeException|Error e){anchored=false;throw e;}
    }
    private static boolean lt(long a,long b){return Long.compareUnsigned(a,b)<0;}
    synchronized SparseAuthInvalidationHostV1.Decision check(SparseAuthInvalidationHostV1.Tuple ids,SparseAuthInvalidationHostV1.Tuple versions,boolean envelope,boolean strong,byte[] bytes,byte[] tag,long now,boolean clockTrusted) throws GeneralSecurityException {
        if(!clockTrusted)anchored=false;
        SparseAuthInvalidationHostV1.Certificate cert=null;
        try {
            if(anchored&&bytes!=null&&tag!=null&&bytes.length==DOMAIN.length+64&&tag.length==32){
                byte[] f=bytes.clone(),t=tag.clone();
                if(Arrays.equals(DOMAIN,Arrays.copyOf(f,DOMAIN.length))&&MessageDigest.isEqual(AuthenticatedCertificateV1.sign(key,f),t)){
                    var b=ByteBuffer.wrap(f);b.position(DOMAIN.length);
                    long iss=b.getLong(),ten=b.getLong(),gen=b.getLong(),cur=b.getLong(),rev=b.getLong(),issued=b.getLong(),expires=b.getLong(),coverage=b.getLong();
                    boolean ok=iss==issuer&&ten==tenant&&rev==revision&&coverage==15&&!lt(issued,minIssued)&&!lt(now,issued)&&lt(now,expires)&&!lt(maxTtl,expires-issued);
                    cert=new SparseAuthInvalidationHostV1.Certificate(gen,cur,issued,expires,ok);
                }
            }
            return cache.check(ids,versions,envelope&&ids!=null&&ids.tenant()==tenant,strong,cert,now);
        } catch(GeneralSecurityException|RuntimeException|Error e){anchored=false;throw e;}
    }
    private static void race(byte[] key) throws Exception {
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            for(int i=0;i<128;i++) {
                var c=make(key,true);
                byte[] old=certificate(4,10,15),ot=AuthenticatedCertificateV1.sign(key,old);
                byte[] event=AuthenticatedEventV1.encode(new AuthenticatedEventV1.Event(1,2,3,5,0,7,1)),et=AuthenticatedEventV1.sign(key,event);
                byte[] fresh=certificate(5,10,15),ft=AuthenticatedCertificateV1.sign(key,fresh);
                var start=new java.util.concurrent.CountDownLatch(1);
                var read=pool.submit(()->{start.await();return eligible(c,ZERO,old,ot,12,true);});
                var revoke=pool.submit(()->{start.await();return c.apply(event,et);});
                start.countDown();
                read.get(5,java.util.concurrent.TimeUnit.SECONDS); // either serialization is legal
                require(revoke.get(5,java.util.concurrent.TimeUnit.SECONDS));
                require(!eligible(c,ONE,old,ot,12,true));
                require(!eligible(c,ZERO,fresh,ft,12,true));
                require(eligible(c,ONE,fresh,ft,12,true));
            }
        }
        System.out.println("JAVA_AUTH_CACHE_RACES=128");
    }
    private static int checks;
    private static void require(boolean b){checks++;if(!b)throw new AssertionError("integrated cache check "+checks);}
    private static final SparseAuthInvalidationHostV1.Tuple IDS=new SparseAuthInvalidationHostV1.Tuple(7,8,2,9),ZERO=new SparseAuthInvalidationHostV1.Tuple(0,0,0,0),ONE=new SparseAuthInvalidationHostV1.Tuple(1,1,1,1);
    private static byte[] certificate(long cursor,long issued,long expires){return AuthenticatedCertificateV1.encode(new AuthenticatedCertificateV1.Cert(1,2,3,cursor,5,issued,expires,15));}
    private static AuthenticatedCacheV1 make(byte[] k,boolean anchored){return new AuthenticatedCacheV1(k,1,2,3,4,5,10,5,4,anchored);}
    private static boolean eligible(AuthenticatedCacheV1 c,SparseAuthInvalidationHostV1.Tuple v,byte[] f,byte[] t,long now,boolean trusted) throws GeneralSecurityException {
        return c.check(IDS,v,true,false,f,t,now,trusted)==SparseAuthInvalidationHostV1.Decision.CLAIMS_ELIGIBLE;
    }
    public static void main(String[] args) throws Exception {
        byte[] k=new byte[32];Arrays.fill(k,(byte)0x42);
        byte[] f=certificate(4,10,15),t=AuthenticatedCertificateV1.sign(k,f);
        long[] ids={7,8,2,9};
        for(int i=0;i<4;i++){
            var c=make(k,true);require(eligible(c,ZERO,f,t,12,true));
            byte[] e=AuthenticatedEventV1.encode(new AuthenticatedEventV1.Event(1,2,3,5,i,ids[i],1)),et=AuthenticatedEventV1.sign(k,e);
            require(c.apply(e,et));require(!eligible(c,ONE,f,t,12,true));
            byte[] fresh=certificate(5,10,15),ft=AuthenticatedCertificateV1.sign(k,fresh);
            require(!eligible(c,ZERO,fresh,ft,12,true));require(eligible(c,ONE,fresh,ft,12,true));
            require(c.check(IDS,ONE,true,true,fresh,ft,12,true)==SparseAuthInvalidationHostV1.Decision.CHECK_AUTHORITY);
            require(!c.apply(e,et));require(!eligible(c,ONE,fresh,ft,12,true));
        }
        int timing=0,accepted=0,tamper=0;
        for(long i=8;i<=16;i++)for(long e=8;e<=22;e++)for(long n=8;n<=22;n++){
            byte[] b=certificate(4,i,e);boolean got=eligible(make(k,true),ZERO,b,AuthenticatedCertificateV1.sign(k,b),n,true);
            require(got==(i>=10&&n>=i&&n<e&&e-i<=5));timing++;if(got)accepted++;
        }
        for(int i=0;i<f.length;i++)for(int bit=0;bit<8;bit++){byte[] b=f.clone();b[i]^=(byte)(1<<bit);require(!eligible(make(k,true),ZERO,b,t,12,true));tamper++;}
        for(int i=0;i<t.length;i++)for(int bit=0;bit<8;bit++){byte[] b=t.clone();b[i]^=(byte)(1<<bit);require(!eligible(make(k,true),ZERO,f,b,12,true));tamper++;}
        var c=make(k,true);require(eligible(c,ZERO,f,t,13,true));require(!eligible(c,ZERO,f,t,12,true));require(!eligible(c,ZERO,f,t,14,true));
        c=make(k,true);require(!eligible(c,ZERO,f,t,12,false));require(!eligible(c,ZERO,f,t,12,true));
        require(!eligible(make(k,false),ZERO,f,t,12,true));
        require(make(k,true).check(new SparseAuthInvalidationHostV1.Tuple(7,8,99,9),ZERO,true,false,f,t,12,true)==SparseAuthInvalidationHostV1.Decision.INVALID);
        c=make(k,true);byte[] e=AuthenticatedEventV1.encode(new AuthenticatedEventV1.Event(1,2,3,5,2,99,1));require(!c.apply(e,AuthenticatedEventV1.sign(k,e)));require(!eligible(c,ZERO,f,t,12,true));
        require(timing==2025&&accepted==105&&tamper==912);
        race(k);
        System.out.println("JAVA_AUTH_CACHE_PASS checks="+checks+" timing="+timing+" accepted="+accepted+" tamper="+tamper);
    }
}
