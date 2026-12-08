package dev.oreslang.runtime.persistence;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import dev.oreslang.runtime.persistence.BatchPersistenceSidecar.*;

/** Real SQLite/JDBC provider integration and subprocess crash/restart test. */
public final class SqlitePersistenceStoreTestMain {
    private static void check(boolean okay,String reason) {if(!okay)throw new AssertionError(reason);}
    private static Write write(String actor,String operation,long epoch,long version,Kind kind,int value) {
        return new Write(new Identity("tenant-a",actor,"main"),operation,epoch,version,1,kind,new byte[]{(byte)value});
    }
    private static void denySnapshot(SqlitePersistenceStore store, Identity id) throws Exception {
        boolean denied=false;
        try { store.loadFenced(id,1); }
        catch(java.sql.SQLException expected) { denied=expected.getMessage().startsWith("INVALID_ACTOR_SNAPSHOT"); }
        check(denied,"invalid snapshot evidence accepted");
    }

    private static void snapshotProofAndEmptyPayload(Path file) throws Exception {
        Identity id=new Identity("tenant-a","snapshot-proof","main");
        try(var store=new SqlitePersistenceStore(file);
            var raw=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
            var sql=raw.createStatement()) {
            store.grantEpoch(id.tenant(),id.actor(),1);
            var snapshot=new Write(id,"snap",1,0,1,Kind.SNAPSHOT,new byte[0]);
            var event=new Write(id,"evt",1,1,1,Kind.EVENT,new byte[0]);
            check(store.commit(List.of(snapshot,event)).stream().allMatch(Result::durable),"empty payload commit failed");
            var recovered=store.loadFenced(id,1);
            check(recovered.snapshotVersion()==1 && recovered.snapshot().length==0
                && recovered.events().size()==1 && recovered.events().get(0).payload().length==0,
                "empty BLOB recovery failed");
            String scope=" WHERE tenant='tenant-a' AND actor='snapshot-proof' AND slot='main'";
            check(sql.executeUpdate("UPDATE state SET snapshot=X'01'"+scope)==1,"alter snapshot fixture");
            denySnapshot(store,id);
            check(sql.executeUpdate("UPDATE state SET snapshot=X''"+scope)==1,"restore snapshot fixture");
            check(sql.executeUpdate("UPDATE state SET snapshot_schema=4294967297"+scope)==1,"wide schema fixture");
            denySnapshot(store,id);
            check(sql.executeUpdate("UPDATE state SET snapshot_schema=1"+scope)==1,"restore schema fixture");
            check(sql.executeUpdate("INSERT INTO ops SELECT tenant,actor,slot,'snap-copy',epoch,expected,kind,schema,payload,version FROM ops"+scope+" AND op='snap'")==1,"duplicate proof fixture");
            denySnapshot(store,id);
            check(sql.executeUpdate("DELETE FROM ops"+scope+" AND op='snap-copy'")==1,"remove duplicate fixture");
            check(store.loadFenced(id,1).snapshotVersion()==1,"restored snapshot rejected");
            check(sql.executeUpdate("DELETE FROM ops"+scope+" AND op='snap'")==1,"missing proof fixture");
            denySnapshot(store,id);
        }
    }

    private static void denyOrphanRecovery(SqlitePersistenceStore store, Identity id) throws Exception {
        boolean denied=false;
        try { store.loadFenced(id,1); }
        catch(java.sql.SQLException expected) { denied=expected.getMessage().contains("INCOMPLETE_ACTOR_JOURNAL"); }
        check(denied,"orphaned journal evidence accepted");
    }

    private static void orphanedJournalEvidence(Path file) throws Exception {
        try(var store=new SqlitePersistenceStore(file);
            var raw=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
            var sql=raw.createStatement()) {
            Identity fresh=new Identity("tenant-a","orphan-fresh","main");
            store.grantEpoch(fresh.tenant(),fresh.actor(),1);
            check(store.loadFenced(fresh,1).version()==0,"fresh actor rejected");
            for(String actor:List.of("orphan-op","orphan-event","orphan-ahead","orphan-zero")) {
                store.grantEpoch("tenant-a",actor,1);
                check(store.commit(List.of(write(actor,"one",1,0,actor.equals("orphan-op")?Kind.SNAPSHOT:Kind.EVENT,7))).get(0).durable(),"fixture commit");
            }
            check(sql.executeUpdate("DELETE FROM state WHERE actor='orphan-op'")==1,"missing snapshot head fixture");
            check(sql.executeUpdate("DELETE FROM state WHERE actor='orphan-event'")==1,"missing event head fixture");
            check(sql.executeUpdate("DELETE FROM ops WHERE actor='orphan-event'")==1,"event-only orphan fixture");
            check(sql.executeUpdate("UPDATE state SET version=0 WHERE actor='orphan-ahead'")==1,"truncated head fixture");
            check(sql.executeUpdate("UPDATE events SET version=0 WHERE actor='orphan-zero'")==1,"hidden invalid event fixture");
            for(String actor:List.of("orphan-op","orphan-event","orphan-ahead","orphan-zero"))
                denyOrphanRecovery(store,new Identity("tenant-a",actor,"main"));
            check(store.loadFenced(fresh,1).version()==0,"cross-actor evidence contaminated fresh recovery");
            // A rejected later write must roll back earlier work in the same batch.
            for(String actor:List.of("orphan-op","orphan-event","orphan-ahead","orphan-zero")) {
                for(String operation:List.of("one","replacement")) {
                    boolean denied=false;
                    try { store.commit(List.of(write(fresh.actor(),"fresh-first",1,0,Kind.SNAPSHOT,8),
                            write(actor,operation,1,0,Kind.SNAPSHOT,7))); }
                    catch(java.sql.SQLException expected) { denied=expected.getMessage().contains("INCOMPLETE_ACTOR_JOURNAL"); }
                    check(denied,"orphaned history accepted new write or duplicate");
                    check(store.loadFenced(fresh,1).version()==0,"failed batch committed earlier actor write");
                }
            }
            check(store.commit(List.of(write(fresh.actor(),"fresh-first",1,0,Kind.SNAPSHOT,8))).get(0).durable(),
                    "healthy actor could not write after rollback");
            check(store.loadFenced(fresh,1).version()==1,"healthy actor head incorrect");

        }
    }

    private static void snapshotReceiptEvidence(Path file) throws Exception {
        try(var store=new SqlitePersistenceStore(file);
            var raw=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
            var sql=raw.createStatement()) {
            var first=write("snapshot-receipt","first",1,0,Kind.SNAPSHOT,3);
            var second=write("snapshot-receipt","second",1,1,Kind.SNAPSHOT,4);
            store.grantEpoch("tenant-a","snapshot-receipt",1);
            var a=store.commit(List.of(first)).get(0);
            check(store.verifyDurableCommit(first,a),"active receipt denied");
            var b=store.commit(List.of(second)).get(0);
            check(store.verifyDurableCommit(first,a) && store.verifyDurableCommit(second,b),"valid supersession denied");
            check(store.commit(List.of(first)).get(0).status()==Status.DUPLICATE,"historical retry denied");
            check(sql.executeUpdate("UPDATE state SET snapshot=X'05' WHERE actor='snapshot-receipt'")==1,"tamper fixture");
            check(!store.verifyDurableCommit(first,a) && !store.verifyDurableCommit(second,b),"invalid active evidence accepted");
            boolean rejected=false;
            try { store.commit(List.of(second)); } catch(java.sql.SQLException expected) { rejected=true; }
            check(rejected,"corrupt snapshot acknowledged");
            check(sql.executeUpdate("UPDATE state SET snapshot=X'04' WHERE actor='snapshot-receipt'")==1,"restore fixture");
            check(store.verifyDurableCommit(first,a),"restored supersession denied");
            check(sql.executeUpdate("INSERT INTO events VALUES('tenant-a','snapshot-receipt','main',2,1,X'04')")==1,"conflicting kind fixture");
            check(!store.verifyDurableCommit(first,a) && !store.verifyDurableCommit(second,b),"event at snapshot version accepted");
        }
    }

    public static void main(String[] args) throws Exception {
        if(args.length==2 && args[0].equals("child")){
            try(var store=new SqlitePersistenceStore(Path.of(args[1]))){
                store.grantEpoch("tenant-a","child",1);
                var result=store.commit(List.of(write("child","committed",1,0,Kind.SNAPSHOT,77)));
                check(result.size()==1 && result.get(0).durable(),"child write was not durable");
                // Never run shutdown hooks or close the connection. Simulate process loss.
                Runtime.getRuntime().halt(0);
            }
            return;
        }
        Path dir=Files.createTempDirectory("oreslang-java-sqlite-");
        Path file=dir.resolve("tenant.db");
        try {
            try(var store=new SqlitePersistenceStore(file);
                var sidecar=new BatchPersistenceSidecar("tenant-a",store,2000,1<<20,1024,256,1<<16,5000)){
                // Direct trusted-host epoch calls must not bypass the same
                // actor-key Unicode/canonicalization checks as Write admission.
                for (String invalid : new String[] {
                        "e" + (char)0x0301,
                        new String(new char[]{(char)0xD800}),
                        new String(new char[]{(char)0xDC00}) }) {
                    boolean rejected = false;
                    try { store.grantEpoch("tenant-a", invalid, 1); }
                    catch (IllegalArgumentException expected) { rejected = true; }
                    check(rejected, "direct SQLite epoch gate accepted noncanonical identity");
                }
                List<CompletionStage<Result>> results=new ArrayList<>();
                for(int i=0;i<1000;i++){
                    String actor="a"+i;
                    store.grantEpoch("tenant-a",actor,1);
                    results.add(sidecar.submit(write(actor,"op"+i,1,0,Kind.SNAPSHOT,42)));
                }
                sidecar.drain().toCompletableFuture().get(30,TimeUnit.SECONDS);
                for(var result:results)check(result.toCompletableFuture().get().durable(),"uncommitted actor state");
            }
            try(var store=new SqlitePersistenceStore(file)){
                var restored=store.loadFenced(new Identity("tenant-a","a999","main"),1);
                check(restored.version()==1 && restored.snapshot()[0]==42,"reopen lost snapshot");
                Write original=write("a999","op999",1,0,Kind.SNAPSHOT,42);
                Result committedAgain=store.commit(List.of(original)).get(0);
                check(committedAgain.status()==Status.DUPLICATE && committedAgain.durable(),
                        "dedupe lost or falsely nondurable");
                check(store.verifyDurableCommit(original,committedAgain),
                        "exact durable SQLite operation proof failed");
                check(!store.verifyDurableCommit(
                        write("a999","op999",1,0,Kind.SNAPSHOT,43),committedAgain),
                        "mutated payload was accepted as durable proof");
                check(!store.verifyDurableCommit(
                        write("a999","op999",1,1,Kind.SNAPSHOT,42),committedAgain),
                        "wrong expected version was accepted as durable proof");
                store.grantEpoch("tenant-a","a999",2);
                check(!store.verifyDurableCommit(original,committedAgain),
                        "stale epoch re-used old durable proof");
                boolean staleReadDenied=false;
                try { store.loadFenced(new Identity("tenant-a","a999","main"),1); }
                catch (SecurityException expected) { staleReadDenied=true; }
                check(staleReadDenied,"stale incarnation bypassed fenced recovery read");
                check(store.loadFenced(new Identity("tenant-a","a999","main"),2).version()==1,
                        "new incarnation could not restore after epoch rotation");
                check(store.commit(List.of(write("a999","op999",1,0,Kind.SNAPSHOT,42))).get(0).status()==Status.STALE_EPOCH,"fence bypassed");
                check(store.commit(List.of(write("a999","event",2,1,Kind.EVENT,65))).get(0).durable(),"journal commit not durable");
                var replay=store.load(new Identity("tenant-a","a999","main"));
                check(replay.version()==2 && replay.snapshotVersion()==1 && replay.events().size()==1 && replay.events().get(0).payload()[0]==65,"journal replay mismatch");
                store.grantEpoch("tenant-a","event-only",1);
                check(store.commit(List.of(write("event-only","first-event",1,0,Kind.EVENT,99))).get(0).durable(),
                    "event-first write failed");
                var eventOnly=store.load(new Identity("tenant-a","event-only","main"));
                check(eventOnly.version()==1 && eventOnly.snapshotVersion()==0 &&
                    eventOnly.snapshot().length==0 && eventOnly.events().size()==1 &&
                    eventOnly.events().get(0).payload()[0]==99,"event-first replay invented snapshot");
                // a999 already has stream version 2 under epoch 2. A fresh
                // actor 'a' would not conflict here, so test the established
                // writer and an unrelated new writer in the SAME batch.
                store.grantEpoch("tenant-a","b",1);
                var mixed=store.commit(List.of(
                    write("a999","conflict",2,0,Kind.SNAPSHOT,1),
                    write("b","first",1,0,Kind.SNAPSHOT,9)));
                check(mixed.get(0).status()==Status.VERSION_CONFLICT && mixed.get(1).durable(),
                    "cross-actor isolation failure");
                check(store.loadFenced(new Identity("tenant-a","a999","main"),2).version()==2,
                    "failed writer changed previous actor state");
                check(store.loadFenced(new Identity("tenant-a","b","main"),1).version()==1,
                    "independent writer was lost after peer conflict");
            }
            // Corrupt the journal deliberately: never silently restore a
            // partial committed event stream as if it were complete state.
            try(var store=new SqlitePersistenceStore(file)) {
                store.grantEpoch("tenant-a","tampered",1);
                check(store.commit(List.of(write("tampered","evt1",1,0,Kind.EVENT,70),
                    write("tampered","evt2",1,1,Kind.EVENT,71))).stream()
                    .allMatch(Result::durable),"tamper fixture did not commit");
            }
            try(var raw=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
                var statement=raw.createStatement()) {
                check(statement.executeUpdate(
                    "DELETE FROM events WHERE tenant='tenant-a' AND actor='tampered' AND version=1")==1,
                    "tamper setup failed");
            }
            try(var store=new SqlitePersistenceStore(file)) {
                boolean rejected=false;
                try { store.loadFenced(new Identity("tenant-a","tampered","main"),1); }
                catch (java.sql.SQLException expected) {
                    rejected=expected.getMessage().contains("INCOMPLETE_ACTOR_JOURNAL");
                }
                check(rejected,"missing committed event did not block actor restoration");
            }
            // Corrupted snapshots and events must abort fenced reactivation.
            try(var store=new SqlitePersistenceStore(file)) {
                for(String actor:List.of("snapshot-null","snapshot-huge","event-huge"))
                    store.grantEpoch("tenant-a",actor,1);
                check(store.commit(List.of(
                    write("snapshot-null","one",1,0,Kind.SNAPSHOT,5),
                    write("snapshot-huge","one",1,0,Kind.SNAPSHOT,6),
                    write("event-huge","one",1,0,Kind.EVENT,7)))
                    .stream().allMatch(Result::durable),"corruption fixture not durably written");
            }
            try(var raw=java.sql.DriverManager.getConnection("jdbc:sqlite:"+file);
                var statement=raw.createStatement()) {
                check(statement.executeUpdate("UPDATE state SET snapshot=NULL WHERE actor='snapshot-null'")==1,
                    "snapshot NULL fixture failed");
                check(statement.executeUpdate("UPDATE state SET snapshot=zeroblob(1048577) WHERE actor='snapshot-huge'")==1,
                    "oversized snapshot fixture failed");
                check(statement.executeUpdate("UPDATE events SET payload=zeroblob(1048577) WHERE actor='event-huge'")==1,
                    "oversized event fixture failed");
            }
            try(var store=new SqlitePersistenceStore(file)) {
                for(String actor:List.of("snapshot-null","snapshot-huge","event-huge")) {
                    boolean rejected=false;
                    try { store.loadFenced(new Identity("tenant-a",actor,"main"),1); }
                    catch(java.sql.SQLException expected) {
                        rejected=expected.getMessage().startsWith("INVALID_ACTOR_") ||
                            expected.getMessage().contains("REPLAY_BYTES_LIMIT");
                    }
                    check(rejected,"malformed persisted actor state was published: "+actor);
                }
            }
            snapshotProofAndEmptyPayload(file);
            snapshotReceiptEvidence(file);
            orphanedJournalEvidence(file);
            Process child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("java.class.path"),SqlitePersistenceStoreTestMain.class.getName(),"child",file.toString())
                .redirectErrorStream(true).start();
            boolean exited=child.waitFor(15,TimeUnit.SECONDS);
            if(!exited)child.destroyForcibly();
            check(exited && child.exitValue()==0,"abrupt child did not commit");
            try(var store=new SqlitePersistenceStore(file)){
                var childState=store.load(new Identity("tenant-a","child","main"));
                check(childState.version()==1 && childState.snapshot()[0]==77,"abrupt exit lost confirmed state");
            }
            System.out.println("PASS Java SQLite WAL/FULL provider (1000 actors, reopen, journal, fencing, abrupt halt)");
        } finally {
            try(var paths=Files.walk(dir)){
                paths.sorted(Comparator.reverseOrder()).forEach(path->{try{Files.deleteIfExists(path);}catch(Exception e){throw new RuntimeException(e);}});
            }
        }
    }
}
