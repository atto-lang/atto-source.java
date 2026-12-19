package dev.oreslang.runtime;

// Host-only integration: real ActorRuntime workers and independent SQLite files.
// Public fixed certificate bytes match the shared Raft effect fixture. No guest lowering,
// remote Proxy authorization or distributed coordinator claim.
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class TheatreActorSettlementTest {
    private static final HexFormat HEX=HexFormat.of();
    private static final String[] KEYS={"ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1","ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c","6e7a1cdd29b0b78fd13af4c5598feff4ef2a97166e3ca6f2e4fbfccd80505bf1"};
    private static final String[] PROOFS={"03f5b72d17a493d5986d203ff65c9d6bda34688645e8ed82734f89dadc063ed1b12d17acfb589819795bc9dfaac4f54509bf79004fda08151dd7a290a11c21d708040836ac21afe341c11953022462e12eaf2bb6bc942d53d4aee80a5213b7c54d518055b021a1695104ef8c8422e63d1b1d16b71fd1859e146a9e0f76047f494303058a02d83153e2eaf4aceb237e99191e5445fef9f98cc59af2e3c7dcdc865f550ad69e383ee1c73d962b7991f1692569e9931780a20b5ac583aeb13ab2bc2dd505","03cd1f49cff4e877fa8f7e52790951aec6c20ad7e5371210abd20e73a9162d4c562bdb824913f0a440a44a92143bae91fba3eabcf1875f69e4c2981e71ef7e9e08043939323f14e07848a1b18875492a8b6712e218cc55ff51e53f846e355dac19d33ac668ae3da729ddaf54b4a329a6eb9d4ed194a1d0197d177658671eb87f7c0505b5f9c3a9a60b1e02e80e22928937cc83e71bdfcfeaba89f6d7602e72b796cbfeece5ee261e3fcc1221f06a89b90b682cdefc506166dd4ec673e93e0fa870840b","039ff6d1a12ec10cf4431bf2752d09895e40c6048f20325eb3143aa3a8fc3c9b5c77d81d72445c0a281dd2697a046bcde7239d5772dddf10cdb32cfe7a85031603040151521f98fb8c3a623faaa02f4ae869b2f18adc359fcd6b246d7bb52333591c58d514fde87083d247e7ef496182c620836b9681e53ce7b66db9f3268ff4a10805d8b4266784ceed879561d691c791eb53182c9bff3e3f0eb0fa3ca057acecc876c321aaed30f0d6eb2c86ede127877dfb436c4d41776baade18783f688f672a06"};
    private static boolean certified(int resource,int delta,String wire)throws Exception{
        if(wire.length()!=390||resource<1||resource>3)return false;
        byte[] proof;
        try{proof=HEX.parseHex(wire);}catch(IllegalArgumentException e){return false;}
        int seen=0;
        for(int offset=0;offset<proof.length;offset+=65){
            int id=Byte.toUnsignedInt(proof[offset]);
            if(id<3||id>5||(seen&(1<<id))!=0)return false;
            seen|=1<<id;
            var message=ByteBuffer.allocate(115);
            message.put("atto-committed-effect-fixture-v1\0".getBytes(StandardCharsets.US_ASCII));
            byte[] block=new byte[16];Arrays.fill(block,(byte)7);message.put(block);
            message.put(HEX.parseHex("ff4859c23330a3cca4d8ad50591d85d308569547a148a030bbb3edc19355ee5d"));
            Arrays.fill(block,(byte)resource);message.put(block);
            message.putLong(1).putLong(delta).put((byte)1).put((byte)id);
            var key=KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(HEX.parseHex("302a300506032b6570032100"+KEYS[id-3])));
            var verifier=Signature.getInstance("Ed25519");verifier.initVerify(key);verifier.update(message.array());
            try{if(!verifier.verify(proof,offset+1,64))return false;}catch(java.security.SignatureException e){return false;}
        }
        return seen==56;
    }
    @TempDir Path root;
    record State(int value, int applied) {}
    record Receipt(int value, Throwable failure) {}
    private static Connection open(Path path) throws SQLException {
        var db=DriverManager.getConnection("jdbc:sqlite:"+path);
        try(var s=db.createStatement()){
            s.execute("PRAGMA journal_mode=WAL");s.execute("PRAGMA synchronous=FULL");
            s.execute("PRAGMA busy_timeout=3000");
        }catch(SQLException e){db.close();throw e;}
        return db;
    }
    private static void provision(Path path,int value)throws SQLException{
        try(var db=open(path);var s=db.createStatement()){
            s.execute("CREATE TABLE actor(slot INTEGER PRIMARY KEY CHECK(slot=1), value INTEGER NOT NULL, applied INTEGER NOT NULL CHECK(applied IN (0,1))) STRICT");
            s.execute("INSERT INTO actor VALUES(1,"+value+",0)");
        }
    }
    private static State state(Connection db)throws SQLException{
        try(var s=db.createStatement();var r=s.executeQuery("SELECT value,applied FROM actor WHERE slot=1")){
            if(!r.next())throw new SQLException("missing resource");
            return new State(r.getInt(1),r.getInt(2));
        }
    }
    private static State state(Path path)throws SQLException{try(var db=open(path)){return state(db);}}
    private static int apply(Path path,int resource,int delta,int expected,String message)throws Exception{
        if(!certified(resource,delta,message))return 0;
        try(var db=open(path);var s=db.createStatement()){
            s.execute("BEGIN IMMEDIATE");
            try{
                var before=state(db);
                if(before.applied()==0&&s.executeUpdate("UPDATE actor SET value=value+("+delta+"),applied=1 WHERE slot=1 AND applied=0")!=1)throw new SQLException("missing effect");
                var after=state(db);
                if(!after.equals(new State(expected,1)))throw new SQLException("effect readback");
                s.execute("COMMIT");return 1;
            }catch(SQLException|RuntimeException e){s.execute("ROLLBACK");throw e;}
        }
    }
    private static Receipt await(LinkedBlockingQueue<Receipt> queue)throws Exception{
        var r=queue.poll(10,TimeUnit.SECONDS);assertNotNull(r,"actor callback did not settle");
        assertNull(r.failure(),()->"actor callback failed: "+r.failure());return r;
    }
    private static boolean complete(Path a,Path b,Path c)throws SQLException{
        return state(a).equals(new State(93,1))&&state(b).equals(new State(7,1))&&state(c).equals(new State(0,1));
    }
    @Test void independentEffectsDoNotPublishBeforeBothActorWorkersSettle()throws Exception{
        Path a=root.resolve("a.db"),b=root.resolve("b.db"),c=root.resolve("c.db");provision(a,100);provision(b,0);provision(c,0);
        var first=new LinkedBlockingQueue<Receipt>();var second=new LinkedBlockingQueue<Receipt>();var third=new LinkedBlockingQueue<Receipt>();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var runtime=new ActorRuntime()){
            var one=runtime.<String>spawnShared(()->(message,context)->{
                try{first.add(new Receipt(apply(a,1,-7,93,message),null));}
                catch(Throwable e){first.add(new Receipt(-1,e));}
            });
            var two=runtime.<String>spawnShared(()->(message,context)->{
                try{entered.countDown();if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test timeout");
                    second.add(new Receipt(apply(b,2,7,7,message),null));}
                catch(Throwable e){second.add(new Receipt(-1,e));}
            });
            var three=runtime.<String>spawnShared(()->(message,context)->{
                try{third.add(new Receipt(apply(c,3,0,0,message),null));}
                catch(Throwable e){third.add(new Receipt(-1,e));}
            });
            try{
                three.getReady().get(5,TimeUnit.SECONDS);
                one.getReady().get(5,TimeUnit.SECONDS);two.getReady().get(5,TimeUnit.SECONDS);
                for(String invalid:new String[]{"",PROOFS[1],PROOFS[0].substring(0,260),PROOFS[0].substring(0,130)+PROOFS[0].substring(0,130)+PROOFS[0].substring(260),"03"+(PROOFS[0].charAt(2)=='0'?"1":"0")+PROOFS[0].substring(3)}){
                    one.send(invalid);assertEquals(0,await(first).value());assertEquals(new State(100,0),state(a));
                }
                one.send(PROOFS[0]);two.send(PROOFS[1]);
                assertTrue(entered.await(5,TimeUnit.SECONDS));assertEquals(1,await(first).value());
                assertEquals(new State(93,1),state(a));assertEquals(new State(0,0),state(b));assertFalse(complete(a,b,c));
                release.countDown();assertEquals(1,await(second).value());assertFalse(complete(a,b,c));
                three.send(PROOFS[2]);assertEquals(1,await(third).value());assertTrue(complete(a,b,c));
                one.send(PROOFS[0]);two.send(PROOFS[1]);assertEquals(1,await(first).value());assertEquals(1,await(second).value());three.send(PROOFS[2]);assertEquals(1,await(third).value());
                assertTrue(complete(a,b,c));assertEquals(100,state(a).value()+state(b).value());
                System.out.println("THEATRE_CERTIFIED_ACTOR_SETTLEMENT_PASS actors=3 independent_stores=3 denials=5 retry=3 guest_atto=0");
            }finally{release.countDown();}
        }
    }
}
