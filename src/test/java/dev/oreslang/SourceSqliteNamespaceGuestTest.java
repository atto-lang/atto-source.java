package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class SourceSqliteNamespaceGuestTest {
    @TempDir Path temporary;

    private Path database() throws Exception {
        Path database = temporary.toRealPath().resolve("users.sqlite");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
                var statement = db.createStatement()) {
            statement.execute("CREATE TABLE users(uuid TEXT PRIMARY KEY, name TEXT, email TEXT)");
            statement.execute("INSERT INTO users VALUES ('id','café','me@example.net'), ('other','second','x')");
        }
        return database;
    }

    private int run(String source, RuntimePermissions permissions) throws Exception {
        Path entry = temporary.resolve("main.atto");
        Files.writeString(entry, source);
        LinkedProgramRunner.validate(entry, Map.of());
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        return LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.FILESYSTEM_READ), permissions,
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(), output, errors).exitStatus();
    }

    @Test void actualImportedReadonlyQueryAndNestedBorrow() throws Exception {
        Path path = database();
        byte[] before = Files.readAllBytes(path);
        Files.writeString(temporary.resolve("access.atto"), """
                import namespace sqlite as db_api from std.db.sqlite;
                define pub module access as
                  fnc read_user_row(mut db_api.Statement statement, String id): Result<String,String> {
                    if statement.bind_text(1, id).is_err() do return Err("bind"); fi
                    val stepped = statement.step();
                    if stepped.is_err() || !stepped.unwrap() do return Err("step"); fi
                    val uuid = statement.column_text(0);
                    val name = statement.column_text(1);
                    val email = statement.column_text(2);
                    if uuid.is_err() || name.is_err() || email.is_err() do return Err("column"); fi
                    if uuid.unwrap() neq id || email.unwrap() neq "me@example.net" do return Err("data"); fi
                    val after = statement.step();
                    if after.is_err() || after.unwrap() do return Err("duplicate"); fi
                    return Ok(name.unwrap());
                  }
                  pub fnc find(mut db_api.Connection db, String id): Result<String,String> {
                    val prepared = db.prepare("SELECT uuid, name, email FROM users WHERE uuid = ?1");
                    if prepared.is_err() do return Err("prepare"); fi
                    val statement = (take! prepared).unwrap();
                    val result = read_user_row(borrow! statement, id);
                    if statement.close().is_err() do return Err("close"); fi
                    return take! result;
                  }
                end
                """);
        String source = """
                import namespace sqlite as db_api from std.db.sqlite;
                import module access from "./access.atto";
                pub susp fnc main(): int {
                  val opened = db_api.open_readonly("%s");
                  if opened.is_err() do return 1; fi
                  val db = (take! opened).unwrap();
                  val result = access.find(borrow! db, "id");
                  if result.is_err() do return 2; fi
                  if result.unwrap() neq "café" do return 3; fi
                  val grouped = db.prepare("SELECT name FROM users WHERE uuid IN (?1,?2) ORDER BY uuid");
                  if grouped.is_err() do return 4; fi
                  val s = (take! grouped).unwrap();
                  if s.bind_text(1,"id").is_err() || s.bind_text(2,"other").is_err() do return 5; fi
                  if !s.step().unwrap() || s.column_text(0).unwrap() neq "café" do return 6; fi
                  if !s.step().unwrap() || s.column_text(0).unwrap() neq "second" do return 7; fi
                  if s.step().unwrap() do return 8; fi
                  if s.close().is_err() || db.close().is_err() do return 9; fi
                  return 42;
                }
                """.formatted(path);
        assertEquals(42, run(source, RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, path.toString())));
        assertArrayEquals(before, Files.readAllBytes(path));
    }

    @Test void actualPermissionDenialAndNoFileCreation() throws Exception {
        Path path = database();
        Path alias = temporary.toRealPath().resolve("alias.sqlite");
        Files.createSymbolicLink(alias, path);
        Path absent = temporary.toRealPath().resolve("absent.sqlite");
        String source = """
                import namespace sqlite from std.db.sqlite;
                pub susp fnc main(): int {
                  if sqlite.open_readonly("%s").is_ok() do return 1; fi
                  return 42;
                }
                """;
        assertEquals(42, run(source.formatted(path), RuntimePermissions.denyAll()));
        assertEquals(42, run(source.formatted(alias), RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, alias.toString())));
        assertEquals(42, run(source.formatted(absent), RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, absent.toString())));
        assertFalse(Files.exists(absent));
    }

    @Test void actualParameterAndLifecycleErrorsAndReadOnlySql() throws Exception {
        Path path = database();
        byte[] before = Files.readAllBytes(path);
        String source = """
                import namespace sqlite from std.db.sqlite;
                pub susp fnc main(): int {
                  val db = sqlite.open_readonly("%s").unwrap();
                  if db.prepare("DELETE FROM users").is_ok() do return 1; fi
                  if db.prepare("SELECT 1; DELETE FROM users").is_ok() do return 2; fi
                  if db.prepare("SELECT load_extension('x')").is_ok() do return 3; fi
                  if db.prepare("ATTACH DATABASE 'x' AS other").is_ok() do return 4; fi
                  val s = db.prepare("SELECT name FROM users WHERE uuid=?1").unwrap();
                  if db.close().is_ok() || s.step().is_ok() || s.column_text(0).is_ok() do return 5; fi
                  if s.bind_text(0,"x").is_ok() do return 6; fi
                  if s.bind_text(1,"id' OR 1=1 --").is_err() || s.step().unwrap() do return 7; fi
                  if s.close().is_err() || s.close().is_ok() do return 8; fi
                  val storage_classes = db.prepare("SELECT 42, NULL, X'3132'").unwrap();
                  if !storage_classes.step().unwrap() do return 9; fi
                  if storage_classes.column_text(0).is_ok() || storage_classes.column_text(1).is_ok() || storage_classes.column_text(2).is_ok() do return 10; fi
                  if storage_classes.close().is_err() || db.close().is_err() || db.close().is_ok() do return 11; fi
                  return 42;
                }
                """.formatted(path);
        assertEquals(42, run(source, RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, path.toString())));
        assertArrayEquals(before, Files.readAllBytes(path));
    }

    private static final String STORE = """
            import namespace sqlite as db_api from std.db.sqlite;
            define serial actor Store as
              state { let Option<db_api.Connection> connection = None; }
              init(String path) using state.write {
                val opened = db_api.open_readonly(path);
                if opened.is_err() do throw! new Error("open failed"); fi
                val db = (take! opened).unwrap();
                self.handle_state(critical-write |s| -> { set s.connection <- Some(take! db); });
              }
              private fnc checkout() -> Option<db_api.Connection> using state.write {
                return self.handle_state(critical-write |s| -> {
                  val current = take! s.connection;
                  set s.connection <- None;
                  return take! current;
                });
              }
              private fnc put(rebind db_api.Connection connection): void using state.write {
                self.handle_state(critical-write |s| -> { set s.connection <- Some(take! connection); });
              }
              receive(ActorMail<int> mail): void using state.write {
                val held = checkout();
                val db = (take! held).unwrap();
                val statement = db.prepare("SELECT name FROM users WHERE uuid = 'id'").unwrap();
                statement.step().unwrap();
                val value = statement.column_text(0).unwrap();
                statement.close().unwrap();
                put(take! db);
                if value neq "café" do throw! new Error("incorrect row"); fi
              }
              tear_down(): void using state.write {
                val held = checkout();
                if held.is_some() do
                  val db = (take! held).unwrap();
                  db.close().unwrap();
                fi
              }
            end
            pub susp fnc main() -> int {
              val store = await spawn Store("%s");
              store.send(1);
              store.send(2);
              stop! store;
              await store.get_done();
              return 42;
            }
            """;

    @Test void serialConnectionIsMovedIntoEachTurnAndClosedOnGracefulStop() throws Exception {
        Path path = database();
        var permissions = RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, path.toString());
        String program = STORE.formatted(path);
        assertEquals(42, run(program, permissions));
        // The second close fails only if the reserved teardown turn actually ran.
        assertActorFailure(program.replace("db.close().unwrap();",
                "db.close().unwrap(); db.close().unwrap();"), permissions);
        assertActorFailure(program.replace("statement.close().unwrap();", ""), permissions);
        assertActorFailure(program.replace("put(take! db);", "db.close().unwrap(); put(take! db);"), permissions);
        assertActorFailure(program, RuntimePermissions.denyAll());
    }

    private void assertActorFailure(String source, RuntimePermissions permissions) throws Exception {
        Path entry = temporary.resolve("main.atto");
        Files.writeString(entry, source);
        LinkedProgramRunner.validate(entry, Map.of());
        var failure = assertThrows(RuntimeException.class, () -> run(source, permissions));
        assertTrue(failure.toString().contains("ActorFailureSnapshotException"), failure.toString());
    }

    @Test void retiringActorsFreeQuotaEvenWithoutAnExplicitClose() throws Exception {
        Path path = database();
        // Exceed the context's 64-slot connection quota cumulatively. A
        // different, task-owned handle must survive every actor's retirement.
        String program = STORE.substring(0, STORE.indexOf("  tear_down")) + """
                end
                pub susp fnc main() -> int {
                  val external = db_api.open_readonly("%1$s").unwrap();
                  let int i = 0;
                  loop {
                    if i == 70 do break; fi
                    val store = await spawn Store("%1$s");
                    stop! store;
                    await store.get_done();
                    set i <- i + 1;
                  }
                  external.close().unwrap();
                  return 42;
                }
                """.formatted(path);
        assertEquals(42, run(program, RuntimePermissions.denyAll()
                .withAllowed(RuntimePermissions.Permission.READ, path.toString())));
    }

    @Test void actorSlotRejectsStatementStorageAndMovedConnectionReuse() throws Exception {
        Path entry = temporary.resolve("main.atto");
        for (String source : new String[] {
                STORE.replace("put(take! db);", "put(take! db); db.close();"),
                STORE.replace("Some(take! db)", "Some(db)"),
                STORE.replace("db_api.Connection", "db_api.Statement")}) {
            Files.writeString(entry, source.formatted("no-db-needed"));
            assertThrows(Exception.class, () -> LinkedProgramRunner.validate(entry, Map.of()), source);
        }
    }

    @Test void compilerRejectsNativeForgeryAndTaskCapture() throws Exception {
        Path entry = temporary.resolve("main.atto");
        for (String source : new String[]{
                "import namespace sqlite from std.db.sqlite; pub susp fnc main(): int { val forged = new sqlite.Connection(); return 42; }",
                "import namespace wrong from std.db.sqlite; pub susp fnc main(): int { return 42; }",
                "define class SqliteNativeHandle as end pub fnc main(): int { return 42; }",
                "import namespace sqlite from std.db.sqlite; pub susp fnc main(): int { val db = sqlite.open_readonly(\"db\").unwrap(); val alias = copy! db; return 42; }",
                "import namespace sqlite from std.db.sqlite; pub susp fnc main(): int { val db = sqlite.open_readonly(\"db\").unwrap(); val alias = copy!! db; return 42; }",
                "import namespace sqlite from std.db.sqlite; pub susp fnc main(): int { val db = sqlite.open_readonly(\"db\").unwrap(); val alias = share! db; return 42; }",
                "import namespace sqlite from std.db.sqlite; pub susp fnc main(): int { val db = sqlite.open_readonly(\"db\").unwrap(); val task_result = task<bool> { val owned = take! db; return owned.close().unwrap(); }; if await task_result do return 1; fi return 42; }"
        }) {
            Files.writeString(entry, source);
            assertThrows(Exception.class, () -> LinkedProgramRunner.validate(entry, Map.of()), source);
        }
    }
}
