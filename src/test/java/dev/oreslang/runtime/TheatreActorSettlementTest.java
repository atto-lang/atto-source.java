package dev.oreslang.runtime;

// Host-only integration: real ActorRuntime workers and independent SQLite files.
// The test supplies an already-committed fixture decision. No guest lowering,
// remote Proxy authorization or distributed coordinator claim.
import java.nio.file.Path;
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
    private static int apply(Path path,int delta,int expected,int message)throws SQLException{
        if(message!=1)return 0; // trusted local fixture decision only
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
    private static boolean complete(Path a,Path b)throws SQLException{
        return state(a).equals(new State(93,1))&&state(b).equals(new State(7,1));
    }
    @Test void independentEffectsDoNotPublishBeforeBothActorWorkersSettle()throws Exception{
        Path a=root.resolve("a.db"),b=root.resolve("b.db");provision(a,100);provision(b,0);
        var first=new LinkedBlockingQueue<Receipt>();var second=new LinkedBlockingQueue<Receipt>();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var runtime=new ActorRuntime()){
            var one=runtime.<Integer>spawnShared(()->(message,context)->{
                try{first.add(new Receipt(apply(a,-7,93,message),null));}
                catch(Throwable e){first.add(new Receipt(-1,e));}
            });
            var two=runtime.<Integer>spawnShared(()->(message,context)->{
                try{entered.countDown();if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test timeout");
                    second.add(new Receipt(apply(b,7,7,message),null));}
                catch(Throwable e){second.add(new Receipt(-1,e));}
            });
            try{
                one.getReady().get(5,TimeUnit.SECONDS);two.getReady().get(5,TimeUnit.SECONDS);
                one.send(0);assertEquals(0,await(first).value());assertEquals(new State(100,0),state(a));
                one.send(1);two.send(1);
                assertTrue(entered.await(5,TimeUnit.SECONDS));assertEquals(1,await(first).value());
                assertEquals(new State(93,1),state(a));assertEquals(new State(0,0),state(b));assertFalse(complete(a,b));
                release.countDown();assertEquals(1,await(second).value());assertTrue(complete(a,b));
                one.send(1);two.send(1);assertEquals(1,await(first).value());assertEquals(1,await(second).value());
                assertTrue(complete(a,b));assertEquals(100,state(a).value()+state(b).value());
                System.out.println("THEATRE_ACTOR_SETTLEMENT_PASS actors=2 independent_stores=2 early_publication_denied=1 retry=2 guest_atto=0");
            }finally{release.countDown();}
        }
    }
}
