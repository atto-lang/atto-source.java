package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Dotted module names and both module bodies. atto-spec import-selectors-v1
 * section 4: the name is one flat logical name, never a nested module.
 */
final class DottedModuleNameTest {
    @TempDir Path temp;

    @Test
    void bothBodyFormsDeclareOneFlatModule() {
        for (String body : List.of("as %s end", "{ %s }")) {
            for (String head : List.of("define module", "define pub module", "pub define module")) {
                Ast.Program program = Parser.parse(head + " foo.bar.baz "
                        + body.formatted("pub fnc one(): int { return 1; }"));
                assertEquals(List.of("foo.bar.baz"), names(program), head);
                assertDoesNotThrow(() -> TypeChecker.check(program));
            }
        }
        assertEquals(List.of("foo", "foo.bar"), names(Parser.parse("define module foo { } define module foo.bar { }")));
        assertEquals(List.of("foo.bar"), names(Parser.parse("define module foo.bar as end")));
    }

    @Test
    void malformedNamesAndBodiesAreRejected() {
        for (String source : List.of(
                "define module foo. as end",
                "define module .foo as end",
                "define module foo..bar as end",
                "define module foo.end as end",
                "define module a.b.c.d.e.f.g.h.i as end",
                "define module foo.bar { end",
                "define module foo.bar as }",
                "define module foo.bar { define module baz { } }",
                "define module foo.bar { } define module foo.bar as end")) {
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)), source);
        }
    }

    @Test
    void qualifiedMembersRunInOneFile() throws Exception {
        assertEquals("42|3|7", run("""
                define module foo.bar.baz as
                  pub fnc twice(int n): int { return scale(n); }
                  fnc scale(int n): int { return n * 2; }
                end
                define module foo.bar {
                  pub fnc one(): int { return 1; }
                }
                define module foo {
                  pub fnc one(): int { return 2; }
                }
                define module shapes.flat {
                  pub define class Point as
                    pub val int x;
                    pub constructor(int x) { self.x = x; }
                  end
                }
                fnc read(borrow shapes.flat.Point p): int { return p.x; }
                pub routine main(): void {
                  stdio.stdout.write(foo.bar.baz.twice(21));
                  stdio.stdout.write("|");
                  stdio.stdout.write(foo.bar.one() + foo.one());
                  stdio.stdout.write("|");
                  val shapes.flat.Point p = new shapes.flat.Point(7);
                  stdio.stdout.write(read(p));
                  return;
                }
                """));
    }

    @Test
    void importsUseTheExactDeclaredName() throws Exception {
        Files.writeString(temp.resolve("library.atto"), """
                define pub module com.example.database {
                  pub define class Row as
                    pub val int id;
                    pub constructor(int id) { self.id = id; }
                  end
                  pub fnc first(): int { return 20; }
                  fnc hidden(): int { return 0; }
                }
                """);
        assertEquals("20|22", run("""
                import module com.example.database from "./library.atto";
                pub routine main(): void {
                  stdio.stdout.write(com.example.database.first());
                  stdio.stdout.write("|");
                  val row = new com.example.database.Row(22);
                  stdio.stdout.write(row.id);
                  return;
                }
                """));
        assertEquals("20", run("""
                import module com.example.database as db from "./library.atto";
                pub routine main(): void { stdio.stdout.write(db.first()); return; }
                """));
        for (String source : List.of(
                "import module com.example from \"./library.atto\"; pub routine main(): void { com.example.first(); return; }",
                "import module database from \"./library.atto\"; pub routine main(): void { database.first(); return; }",
                "import module com.example.database from \"./library.atto\"; pub routine main(): void { com.example.database.hidden(); return; }",
                "import module com.example.database as db from \"./library.atto\"; pub routine main(): void { com.example.database.first(); return; }")) {
            assertThrows(Exception.class, () -> run(source), source);
        }
    }

    @Test
    void prefixesAndSuffixesOfADottedNameAreNotModules() {
        String module = "define module foo.bar { pub fnc open(): int { return 2; } }\n";
        for (String call : List.of("foo.open()", "bar.open()")) {
            assertThrows(Exception.class, () -> TypeChecker.check(Parser.parse(
                    module + "fnc main(): int { return " + call + "; }")), call);
        }
    }

    @Test
    void aNameInScopeCannotShareTheFirstComponentOfAUsedPath() {
        String module = "define module user.store { pub fnc size(): int { return 1; } }\n";
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                module + "fnc f(int user): int { return user + user.store.size(); }"));
        assertTrue(failure.getMessage().contains("E_MODULE_PATH_AMBIGUOUS"), failure::getMessage);
        // The same local is fine in a function that does not use the path.
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(module
                + "fnc f(int user): int { return user; }\nfnc g(): int { return user.store.size(); }")));
    }

    @Test
    void untrustedActorsCannotCallDottedImports() {
        Ast.Program program = Parser.parse("""
                import module foo.bar from "./library.atto";
                pub untrusted actor fnc worker(): void { foo.bar.run(); return; }
                """);
        SecurityException failure = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));
        assertTrue(failure.getMessage().contains("untrusted actor cannot"), failure::getMessage);
        Ast.Program template = Parser.parse("""
                import module foo.bar from "./library.atto";
                pub untrusted actor fnc worker(): void { val s = `${foo.bar.run()}`; return; }
                """);
        assertThrows(SecurityException.class, () -> CapabilityChecker.check(template, IsolatePolicy.developer()));
    }

    @Test
    void templateInterpolationsCallModules() throws Exception {
        for (String name : List.of("store", "user.store")) {
            String module = "define module " + name + " { pub fnc size(): string { return \"1\"; } }\n";
            for (String template : List.of("`n=${" + name + ".size()}`", "`n=${`${" + name + ".size()}`}`")) {
                assertEquals("n=1", run(module
                        + "pub routine main(): void { stdio.stdout.write(" + template + "); return; }"), template);
            }
        }
        Files.writeString(temp.resolve("library.atto"),
                "define pub module user.store { pub fnc size(): string { return \"2\"; } }\n");
        assertEquals("n=2", run("""
                import module user.store from "./library.atto";
                pub routine main(): void { stdio.stdout.write(`n=${user.store.size()}`); return; }
                """));
        // The names in an interpolation belong to the enclosing scope, in both directions.
        String module = "define module user.store { pub fnc size(): string { return \"1\"; } }\n";
        for (String body : List.of("return `${user.store.size()}`;", "val s = user.store.size(); return `${user}`;")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(module + "fnc f(string user): string { " + body + " }"), body);
            assertTrue(failure.getMessage().contains("E_MODULE_PATH_AMBIGUOUS"), failure::getMessage);
        }
    }

    @Test
    void aRenamedReceiverFollowsTheSameRule() throws Exception {
        String source = """
                define module user.store { pub fnc size(): int { return 1; } }
                define class Counter as
                  let int count = 41;
                  pub bump(mut RECEIVER)() -> int {
                    set RECEIVER.count <- RECEIVER.count + user.store.size();
                    return RECEIVER.count;
                  }
                end
                pub routine main(): void { val c = new Counter(); stdio.stdout.write(c.bump()); return; }
                """;
        assertEquals("42", run(source.replace("RECEIVER", "me")));
        Exception failure = assertThrows(Exception.class, () -> run(source.replace("RECEIVER", "user")));
        assertTrue(failure.getMessage().contains("E_MODULE_PATH_AMBIGUOUS"), failure::getMessage);
    }

    @Test
    void aNameCountsOnlyInItsOwnCallable() throws Exception {
        String module = "define module foo.bar { pub fnc one(): int { return 1; } }\n";
        String main = "pub routine main(): void { stdio.stdout.write(answer()); return; }\n";
        for (String visibility : List.of("pub ", "")) {
            assertEquals("42", run(module + """
                    define class Counter as
                      let int count = 40;
                      VISIBLE plus(mut self)(int foo) -> int { return self.count + foo; }
                      VISIBLE path(mut self)() -> int { return foo.bar.one(); }
                      pub sum(mut self)() -> int { return self.plus(1) + self.path(); }
                    end
                    fnc answer(): int { val c = new Counter(); return c.sum(); }
                    """.replace("VISIBLE ", visibility) + main));
        }
        assertEquals("42", run(module + "fnc foo(): int { return 41; }\n"
                + "fnc answer(): int { return foo() + foo.bar.one(); }\n" + main));
    }

    @Test
    void fieldsAndNamesSharedWithAShortModuleAreAmbiguous() throws Exception {
        String module = "define module foo.bar { pub fnc one(): int { return 1; } }\n";
        String shorter = "define module foo { pub fnc two(): int { return 2; } }\n";
        for (String source : List.of(
                "define class C as let int foo = 1; pub fnc path(mut self): int { return foo.bar.one(); } end",
                "define class C as let int foo = 1; pub path(mut self)() -> int { return foo.bar.one(); } end",
                "define class C as let int foo = 1; path() -> int { return foo.bar.one(); } end",
                shorter + "fnc f(): int { val int foo = 1; return foo + foo.bar.one(); }")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(module + source), source);
            assertTrue(failure.getMessage().contains("E_MODULE_PATH_AMBIGUOUS"), failure::getMessage);
        }
        assertEquals("3", run(module + shorter
                + "pub routine main(): void { stdio.stdout.write(foo.two() + foo.bar.one()); return; }"));
    }

    private static List<String> names(Ast.Program program) {
        return program.modules().stream().map(Ast.ModuleDecl::name)
                .filter(name -> !name.equals(Parser.ROOT_MODULE)).toList();
    }

    private String run(String source) throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, new ByteArrayOutputStream());
        return output.toString(StandardCharsets.UTF_8);
    }
}
