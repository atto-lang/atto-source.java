package dev.oreslang.compiler.sql;

import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static dev.oreslang.compiler.sql.SqlBindingPlanV1.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

final class SqlAttestedReadPlanV1Test {
    private static final String DDL="CREATE TABLE orders(id INTEGER NOT NULL,note TEXT,active INTEGER NOT NULL,total REAL NOT NULL) STRICT";
    private static final List<SqlSchemaIdentityV1.Table> SCHEMA=List.of(new SqlSchemaIdentityV1.Table("orders",List.of(
            new SqlSchemaIdentityV1.Column("id",INT,false,false),new SqlSchemaIdentityV1.Column("note",TEXT,true,false),
            new SqlSchemaIdentityV1.Column("active",BOOL,false,false),new SqlSchemaIdentityV1.Column("total",FLOAT,false,false))));
    private static final SqlAttestedReadPlanV1 PLAN=SqlAttestedReadPlanV1.check(SCHEMA,"select id,note,active,total from orders where id = :id");

    @Test void realMemoryAndDiskAndSchemaDrift() throws Exception {
        var file=java.nio.file.Files.createTempFile("atto-schema-", ".db");
        try {
            for(var url:List.of("jdbc:sqlite::memory:","jdbc:sqlite:"+file)) {
                try(var db=DriverManager.getConnection(url)) {
                    try(var s=db.createStatement()) {s.execute(DDL);s.execute("INSERT INTO orders VALUES (7,NULL,1,9.5)");}
                    var owner=new Object();
                    var session=SqlOwnedReadSessionV1.open(owner,1,PLAN.schemaIdentity(),PLAN.schemaIdentity(),db);
                    try {
                        assertEquals(List.of(Arrays.asList(7L,null,true,9.5d)),PLAN.readOwned(session,owner,1,Map.of("id",7L),1,0));
                        assertTrue(db.getAutoCommit());
                        assertEquals(List.of(),PLAN.readOwned(session,owner,1,Map.of("id",8L),1,0));
                    } finally {session.close(owner,1);}
                }
            }
            try(var db=DriverManager.getConnection("jdbc:sqlite:"+file)) {
                try(var s=db.createStatement()) {s.execute("ALTER TABLE orders ADD COLUMN extra TEXT");}
                var owner=new Object();
                var session=SqlOwnedReadSessionV1.open(owner,2,PLAN.schemaIdentity(),PLAN.schemaIdentity(),db);
                assertThrows(SQLException.class,()->PLAN.readOwned(session,owner,2,Map.of("id",7L),1,0));
                assertTrue(db.isClosed());
            }
        } finally {java.nio.file.Files.deleteIfExists(file);}
    }

    @Test void wrongPhysicalSchemaIsDeniedAndSessionRetires() throws Exception {
        for(var ddl:List.of(DDL.replace(" STRICT",""),DDL.replace("note TEXT","note BLOB"),DDL.replace("note TEXT","note TEXT NOT NULL"),
                DDL.replace("note TEXT","note TEXT DEFAULT NULL"),"CREATE VIEW orders AS SELECT 1 id,NULL note,1 active,1.0 total")) {
            try(var db=DriverManager.getConnection("jdbc:sqlite::memory:")) {
                try(var s=db.createStatement()){s.execute(ddl);}
                var owner=new Object();
                var session=SqlOwnedReadSessionV1.open(owner,1,PLAN.schemaIdentity(),PLAN.schemaIdentity(),db);
                assertThrows(SQLException.class,()->PLAN.readOwned(session,owner,1,Map.of("id",7L),1,0),ddl);
                assertTrue(db.isClosed());
            }
        }
    }

    private static SqlAsyncReadGateV1.Completion awaitCompletion(SqlAsyncOwnedSessionV1 session, Object owner,
                                                                  SqlAsyncReadGateV1.Ticket ticket) throws Exception {
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime()<deadline) {
            var result=session.poll(owner,1,ticket);
            if (result.status()!=SqlAsyncReadGateV1.Status.PENDING) return result;
            Thread.sleep(1);
        }
        throw new AssertionError("async read timeout");
    }

    @Test void actualAsyncReadAndTerminalCloseMemoryAndDisk() throws Exception {
        var file=java.nio.file.Files.createTempFile("atto-async-schema-", ".db");
        try {
            for (String url : List.of("jdbc:sqlite::memory:","jdbc:sqlite:"+file)) {
                try (var db=DriverManager.getConnection(url)) {
                    try (var s=db.createStatement()) { s.execute(DDL);s.execute("INSERT INTO orders VALUES(7,NULL,1,9.5)"); }
                    Object owner=new Object();
                    var session=PLAN.openAsync(owner,1,db);
                    assertThrows(IllegalArgumentException.class,()->PLAN.submitOwned(session,new Object(),1,Map.of("id",7L),1,0));
                    assertThrows(IllegalArgumentException.class,()->PLAN.submitOwned(session,owner,1,Map.of("id","7"),1,0));
                    assertThrows(IllegalArgumentException.class,()->PLAN.submitOwned(session,owner,1,Map.of("id",7L),0,0));
                    var arguments=new java.util.LinkedHashMap<String,Object>();
                    arguments.put("id",7L);
                    var ticket=PLAN.submitOwned(session,owner,1,arguments,1,0);
                    arguments.put("id",8L);
                    assertThrows(IllegalStateException.class,()->session.closeAsync(owner,1));
                    var result=awaitCompletion(session,owner,ticket);
                    assertEquals(SqlAsyncReadGateV1.Status.READY,result.status());
                    assertEquals(List.of(Arrays.asList(7L,null,true,9.5d)),result.rows());
                    assertEquals(SqlAsyncReadGateV1.Status.STALE,session.poll(owner,1,ticket).status());
                    var close=session.closeAsync(owner,1);
                    assertFalse(session.cancel(owner,1,close));
                    assertEquals(SqlAsyncReadGateV1.Status.READY,awaitCompletion(session,owner,close).status());
                    assertTrue(db.isClosed());
                    assertThrows(IllegalStateException.class,()->PLAN.submitOwned(session,owner,1,Map.of("id",7L),1,0));
                }
            }
        } finally {java.nio.file.Files.deleteIfExists(file);}
    }

    @Test void rejectsMutatingPlanAndDifferentLogicalSchema() throws Exception {
        assertThrows(IllegalArgumentException.class,()->SqlAttestedReadPlanV1.check(SCHEMA,"delete from orders where id = :id"));
        try(var db=DriverManager.getConnection("jdbc:sqlite::memory:")) {
            var owner=new Object();String other="a".repeat(64);
            var session=SqlOwnedReadSessionV1.open(owner,1,other,other,db);
            try {assertThrows(IllegalArgumentException.class,()->PLAN.readOwned(session,owner,1,Map.of("id",7L),1,0));assertFalse(db.isClosed());}
            finally {session.close(owner,1);}
        }
    }
}
