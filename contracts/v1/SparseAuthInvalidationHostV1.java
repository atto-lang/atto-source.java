import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Standalone host reference; trusted adapter owns authentication, clock and canonical ID mapping.
 *  Recovery requires a verified newer generation retaining every known floor. No eviction or guest integration. */
public final class SparseAuthInvalidationHostV1 {
    enum Kind { USER, SESSION, TENANT, POLICY }
    enum Decision { INVALID, CHECK_AUTHORITY, CLAIMS_ELIGIBLE }
    record Key(Kind kind, long id) {}
    record Floor(Key key, long version) {}
    record Certificate(long generation, long cursor, long issued, long expires, boolean authenticated) {}
    record Tuple(long user, long session, long tenant, long policy) {}
    private Map<Key,Long> floors = new HashMap<>();
    private long generation;
    private long cursor, lastNow;
    private final int capacity;
    private boolean ready;
    private static boolean less(long a,long b) { return Long.compareUnsigned(a,b)<0; }
    SparseAuthInvalidationHostV1(long generation,long cursor,int capacity,List<Floor> entries,boolean verified) {
        this.generation=generation; this.cursor=cursor; this.capacity=capacity;
        ready=verified && cursor!=-1L && capacity>=0 && entries!=null && entries.size()<=capacity;
        if (ready) for (Floor f:entries) {
            if (f==null || f.key()==null || f.key().kind()==null || floors.putIfAbsent(f.key(),f.version())!=null) {
                ready=false; break;
            }
        }
    }
    synchronized boolean apply(long gen,long seq,Key key,long version,boolean authenticated) {
        if (!ready || !authenticated || gen!=generation || cursor==-1L || seq!=cursor+1 ||
            key==null || key.kind()==null || less(version,floors.getOrDefault(key,0L)) ||
            (!floors.containsKey(key) && floors.size()>=capacity)) { ready=false; return false; }
        try { floors.put(key,version); } catch (OutOfMemoryError ex) { ready=false; throw ex; }
        cursor=seq; if (seq==-1L) ready=false; return true;
    }
    synchronized boolean recover(long gen,long seq,List<Floor> entries,boolean verified,boolean clockTrusted,long now) {
        if (ready || !verified || !clockTrusted || less(now,lastNow) || !less(generation,gen)) return false;
        var candidate=new SparseAuthInvalidationHostV1(gen,seq,capacity,entries,true);
        if (!candidate.ready) return false;
        for (var old:floors.entrySet()) {
            Long incoming=candidate.floors.get(old.getKey());
            if (incoming==null || less(incoming,old.getValue())) return false;
        }
        floors=candidate.floors; generation=gen; cursor=seq; lastNow=now; ready=true;
        return true;
    }
    synchronized Decision check(Tuple ids,Tuple versions,boolean envelopeValid,boolean strong,Certificate cert,long now) {
        if (less(now,lastNow)) ready=false;
        if (less(lastNow,now)) lastNow=now;
        if (!envelopeValid || ids==null || versions==null) return Decision.INVALID;
        if (strong || !ready || cert==null || !cert.authenticated() || cert.generation()!=generation ||
            cert.cursor()!=cursor || less(now,cert.issued()) || !less(now,cert.expires()))
            return Decision.CHECK_AUTHORITY;
        if (less(versions.user(),floors.getOrDefault(new Key(Kind.USER,ids.user()),0L)) ||
            less(versions.session(),floors.getOrDefault(new Key(Kind.SESSION,ids.session()),0L)) ||
            less(versions.tenant(),floors.getOrDefault(new Key(Kind.TENANT,ids.tenant()),0L)) ||
            less(versions.policy(),floors.getOrDefault(new Key(Kind.POLICY,ids.policy()),0L)))
            return Decision.CHECK_AUTHORITY;
        return Decision.CLAIMS_ELIGIBLE;
    }
    private static Tuple tuple(long v) { return new Tuple(v,v,v,v); }
    private static Certificate cert(long c) { return new Certificate(1,c,10,20,true); }
    private static void require(boolean ok) { if (!ok) throw new AssertionError("authorization reference regression"); }
    public static void main(String[] args) {
        int checks=0;
        for (Kind kind:Kind.values()) {
            var c=new SparseAuthInvalidationHostV1(1,0,4,List.of(),true);
            require(c.check(tuple(7),tuple(0),true,false,cert(0),10)==Decision.CLAIMS_ELIGIBLE);
            require(c.apply(1,1,new Key(kind,7),2,true));
            require(c.check(tuple(7),tuple(2),true,false,cert(0),11)==Decision.CHECK_AUTHORITY);
            require(c.check(tuple(7),tuple(1),true,false,cert(1),11)==Decision.CHECK_AUTHORITY);
            require(c.check(tuple(7),tuple(2),true,false,cert(1),11)==Decision.CLAIMS_ELIGIBLE);
            require(c.check(tuple(7),tuple(2),true,true,cert(1),11)==Decision.CHECK_AUTHORITY);
            checks+=6;
        }
        var c=new SparseAuthInvalidationHostV1(1,0,1,List.of(),true);
        require(c.apply(1,1,new Key(Kind.USER,7),1,true));
        require(!c.apply(1,2,new Key(Kind.SESSION,7),1,true));
        require(!c.apply(1,2,new Key(Kind.USER,7),2,true));
        require(c.check(tuple(7),tuple(2),true,false,cert(1),11)==Decision.CHECK_AUTHORITY);
        c=new SparseAuthInvalidationHostV1(1,0,1,List.of(),true);
        require(c.check(tuple(7),tuple(0),true,false,cert(0),21)==Decision.CHECK_AUTHORITY);
        require(c.check(tuple(7),tuple(0),true,false,cert(0),15)==Decision.CHECK_AUTHORITY);
        c=new SparseAuthInvalidationHostV1(1,-1L,1,List.of(),true);
        require(!c.apply(1,0,new Key(Kind.USER,7),1,true));
        for (long now=9;now<=21;now++) {
            c=new SparseAuthInvalidationHostV1(1,0,4,List.of(),true);
            Decision expected=now>=10 && now<20 ? Decision.CLAIMS_ELIGIBLE : Decision.CHECK_AUTHORITY;
            require(c.check(tuple(7),tuple(0),true,false,cert(0),now)==expected);
            checks++;
        }
        c=new SparseAuthInvalidationHostV1(1,-2L,4,List.of(),true);
        require(c.apply(1,-1L,new Key(Kind.USER,7),1,true));
        require(c.check(tuple(7),tuple(1),true,false,cert(-1L),10)==Decision.CHECK_AUTHORITY);
        c=new SparseAuthInvalidationHostV1(1,-1L,4,List.of(),true);
        require(c.check(tuple(7),tuple(0),true,false,cert(-1L),10)==Decision.CHECK_AUTHORITY);
        c=new SparseAuthInvalidationHostV1(1,0,4,null,true);
        require(c.check(tuple(7),tuple(0),true,false,cert(0),10)==Decision.CHECK_AUTHORITY);
        c=new SparseAuthInvalidationHostV1(1,0,4,java.util.Arrays.asList((Floor)null),true);
        require(c.check(tuple(7),tuple(0),true,false,cert(0),10)==Decision.CHECK_AUTHORITY);
        var key=new Key(Kind.USER,7);
        c=new SparseAuthInvalidationHostV1(1,1,4,List.of(new Floor(key,2)),true);
        require(c.check(tuple(7),tuple(2),true,false,cert(1),11)==Decision.CLAIMS_ELIGIBLE);
        require(!c.apply(1,3,key,3,true));
        require(!c.recover(1,1,List.of(new Floor(key,2)),true,true,12));
        require(!c.recover(2,0,List.of(),true,true,12));
        require(!c.recover(2,0,List.of(new Floor(key,1)),true,true,12));
        require(!c.recover(2,0,List.of(new Floor(key,2)),false,true,12));
        require(!c.recover(2,0,List.of(new Floor(key,2)),true,false,12));
        require(!c.recover(2,0,List.of(new Floor(key,2)),true,true,10));
        require(c.recover(2,0,List.of(new Floor(key,3)),true,true,12));
        require(c.check(tuple(7),tuple(3),true,false,cert(0),12)==Decision.CHECK_AUTHORITY);
        var fresh=new Certificate(2,0,10,20,true);
        require(c.check(tuple(7),tuple(2),true,false,fresh,12)==Decision.CHECK_AUTHORITY);
        require(c.check(tuple(7),tuple(3),true,false,fresh,12)==Decision.CLAIMS_ELIGIBLE);
        // Match Rust/Cranelift recovery vectors at the unsigned sign boundary.
        for (int mask=0;mask<16;mask++) {
            var fs=new java.util.ArrayList<Floor>();
            long[] v=new long[4];
            Kind[] kinds=Kind.values();
            for (int i=0;i<4;i++) {
                v[i]=(mask&(1<<i))!=0 ? -1L : Long.MIN_VALUE;
                fs.add(new Floor(new Key(kinds[i],7),v[i]));
            }
            for(int omitted=0;omitted<4;omitted++) {
                c=new SparseAuthInvalidationHostV1(1,0,4,fs,true);
                require(!c.apply(1,2,fs.get(omitted).key(),-1L,true));
                var partial=new java.util.ArrayList<>(fs);
                partial.remove(omitted);
                require(!c.recover(2,0,partial,true,true,10));
                var rollback=new java.util.ArrayList<>(fs);
                rollback.set(omitted,new Floor(fs.get(omitted).key(),v[omitted]-1));
                require(!c.recover(2,0,rollback,true,true,10));
                require(c.recover(2,0,fs,true,true,10));
                var certificate=new Certificate(2,0,10,20,true);
                long[] stale=v.clone();
                stale[omitted]--;
                require(c.check(tuple(7),new Tuple(stale[0],stale[1],stale[2],stale[3]),true,false,certificate,10)==Decision.CHECK_AUTHORITY);
                require(c.check(tuple(7),new Tuple(v[0],v[1],v[2],v[3]),true,false,certificate,10)==Decision.CLAIMS_ELIGIBLE);
                checks+=6;
            }
        }
        System.out.println("SPARSE_AUTH_HOST_V1_PASS checks="+(checks+24));
    }
}
