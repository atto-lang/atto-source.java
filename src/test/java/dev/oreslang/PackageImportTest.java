package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs guests that import another package by name. Every accepted guest prints its result. */
final class PackageImportTest {
    private static final String BAZ = "[package]\nname = \"@acme.bar.baz\"\nversion = \"1.0.0\"\n";
    @TempDir Path temp;

    @BeforeEach
    void packages() throws Exception {
        put("app/.atto.pkg.toml", "[package]\nname = \"@acme.bar.app\"\nversion = \"1.0.0\"\n"
                + "[dependencies]\n\"@acme.bar.baz\" = { path = \"../baz\" }\n");
        put("baz/.atto.pkg.toml", BAZ + "[namespaces]\ndefault = \"src/lib.atto\"\n");
    }

    private void put(String name, String text) throws Exception {
        Path path = temp.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private String run(String source, Map<String, String> environment) throws Exception {
        put("app/src/main.atto", source);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(temp.resolve("app/src/main.atto"), IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), environment, out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    private String run(String body) throws Exception {
        return run("import default as baz from pkg '@acme.bar.baz';\n" + body, Map.of());
    }

    private static String print(String value) {
        return "pub routine main(): void { stdio.stdout.write(" + value + "); }\n";
    }

    private void rejects(String body, String reason) {
        var failure = assertThrows(IllegalArgumentException.class, () -> run(body));
        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
    }

    private static final String BOX = "define class Duo as\n  pub int left;\n  pub constructor(int left) { self.left = left; }\n"
            + "  pub mtd total(): int { return self.left * 2; }\nend\n";

    @Test
    void explicitModuleUsesTheDeclaredExportedSubpath() throws Exception {
        put("baz/.atto.pkg.toml", BAZ + "[namespaces]\nrouting = \"src/lib.atto\"\n"
                + "[exports]\n\"public/router\" = \"routing\"\n");
        put("baz/src/lib.atto", "namespace routing;\ndefine pub module router as\n"
                + "pub fnc twice(int value): int { return value * 2; }\nend\n");
        String imported = "import module router from pkg '@acme.bar.baz/public/router';\n";
        assertEquals("42", run(imported + print("router.twice(21)"), Map.of()));
        assertEquals("42", run(imported.replace("router from", "router as alias from")
                + print("alias.twice(21)"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> run(imported.replace("public/router", "src/lib.atto")
                + print("router.twice(21)"), Map.of()));
        put("baz/src/lib.atto", "namespace routing;\ndefine private module router as\n"
                + "pub fnc twice(int value): int { return value * 2; }\nend\n");
        assertThrows(IllegalArgumentException.class, () -> run(imported + print("router.twice(21)"), Map.of()));
    }

    @Test
    void qualifiedPublicInterfaceCanBeImplementedByAPackageConsumer() throws Exception {
        put("baz/.atto.pkg.toml", BAZ + "[namespaces]\napi = \"src/lib.atto\"\n"
                + "[exports]\napi = \"api\"\n");
        put("baz/src/lib.atto", """
                namespace api;
                define pub module api as
                  define pub interface Reader as
                    fnc read(): int;
                  end
                  define interface Hidden as
                    fnc read(): int;
                  end
                  pub fnc invoke(Reader reader): int { return reader.read(); }
                end
                """);
        String imported = "import module api as api_alias from pkg '@acme.bar.baz/api';\n";
        String implementation = """
                define class ReaderImpl implements api_alias.Reader as
                  pub read(): int { return 42; }
                end
                pub routine main(): void {
                  val reader = new ReaderImpl();
                  stdio.stdout.write(api_alias.invoke(reader));
                }
                """;
        assertEquals("42", run(imported + implementation, Map.of()));
        IllegalArgumentException hidden = assertThrows(IllegalArgumentException.class,
                () -> run(imported + implementation.replace("api_alias.Reader", "api_alias.Hidden"), Map.of()));
        assertTrue(hidden.getMessage().contains("unknown interface"), hidden.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> run(imported + implementation.replace("pub read(): int", "pub other(): int"), Map.of()));
    }

    @Test
    void packagesThatNeedEachOtherRunAndWarnOnTheCallersStream() throws Exception {
        put("baz/.atto.pkg.toml", BAZ + "[dependencies]\n\"@acme.net.http\" = { path = \"../net\" }\n"
                + "[namespaces]\ndefault = \"src/lib.atto\"\n");
        put("net/.atto.pkg.toml", "[package]\nname = \"@acme.net.http\"\nversion = \"1.4.2\"\n"
                + "[dependencies]\n\"@acme.bar.baz\" = { path = \"../baz\" }\n"
                + "[namespaces]\ndefault = \"src/lib.atto\"\n");
        put("baz/src/lib.atto", "import default as web from pkg '@acme.net.http';\n"
                + "pub fnc one(): int { return 1; }\npub fnc answer(): int { return web.more(); }\n");
        put("net/src/lib.atto", "import default as baz from pkg '@acme.bar.baz';\n"
                + "pub fnc more(): int { return baz.one() + 41; }\n");
        put("app/src/main.atto", "import default as baz from pkg '@acme.bar.baz';\n" + print("baz.answer()"));
        // The packages are checked even when a file imports none of them.
        put("app/src/plain.atto", "pub fnc main(): int { return 0; }\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        ByteArrayOutputStream checked = new ByteArrayOutputStream();
        ByteArrayOutputStream graphed = new ByteArrayOutputStream();
        ByteArrayOutputStream linked = new ByteArrayOutputStream();
        ByteArrayOutputStream host = new ByteArrayOutputStream();
        PrintStream before = System.err;
        System.setErr(new PrintStream(host, true, StandardCharsets.UTF_8));
        try {
            LinkedProgramRunner.run(temp.resolve("app/src/main.atto"), IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), Set.of(), Map.of(), out, err);
            LinkedProgramRunner.validate(temp.resolve("app/src/main.atto"), Map.of(), null,
                    PermissionCheckMode.COMPILE, false, checked);
            LinkedProgramRunner.validateStaticSourceGraph(temp.resolve("app/src/plain.atto"), Map.of(), graphed);
            LinkedProgramRunner.validateCheckedSourceGraph(temp.resolve("app/src/main.atto"), Map.of(), linked);
        } finally {
            System.setErr(before);
        }
        assertEquals("42", out.toString(StandardCharsets.UTF_8));
        String warned = err.toString(StandardCharsets.UTF_8);
        assertTrue(warned.contains("W_PACKAGE_CYCLE"), warned);
        assertTrue(warned.contains("@acme.bar.baz -> @acme.net.http -> @acme.bar.baz"), warned);
        assertTrue(checked.toString(StandardCharsets.UTF_8).contains("W_PACKAGE_CYCLE"));
        assertTrue(graphed.toString(StandardCharsets.UTF_8).contains("W_PACKAGE_CYCLE"));
        assertTrue(linked.toString(StandardCharsets.UTF_8).contains("W_PACKAGE_CYCLE"));
        assertFalse(host.toString(StandardCharsets.UTF_8).contains("W_PACKAGE_CYCLE"));
    }

    @Test
    void reexportedClassIsUsable() throws Exception {
        put("baz/src/pair.atto", "pub " + BOX);
        put("baz/src/lib.atto", "export pub class Duo from './pair.atto';\n");
        assertEquals("42", run(print("new baz.Duo(21).total()")));
    }

    @Test
    void reexportedFunctionKeepsItsOwnTypes() throws Exception {
        String make = "pub " + BOX + "pub fnc make(): Duo { return new Duo(21); }\n";
        put("baz/src/pair.atto", make);
        put("baz/src/lib.atto", "export pub class Duo from './pair.atto';\nexport pub fnc make from './pair.atto';\n");
        assertEquals("42", run(print("baz.make().total()")));
        // Another type called Duo must never stand in for the one make() returns.
        put("baz/src/lib.atto", "export pub fnc make from './pair.atto';\npub " + BOX);
        rejects(print("baz.make().total()"), "re-export that type");
    }

    @Test
    void reexportsRejectWhatThisCompilerCannotLink() {
        for (String line : List.of("export pub twice from './x.atto';", "export pub trait T from './x.atto';",
                "export pub[pkg] fnc twice from './x.atto';", "export pub class A as B from './x.atto';",
                "export pub fnc twice from pkg '@acme.bar.baz';", "export pub fnc twice from 'core.num';",
                "export pub fnc a as c, b as c from './x.atto';", "export pub fnc twice from './x.atto'")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(line + "\n"), line);
        }
        assertEquals(1, Parser.parse("export pub fnc a from './x.atto';\nexport pub fnc a from './x.atto';\n").imports().size());
    }

    @Test
    void namedImportsFollowReexportsInsideAPackage() throws Exception {
        put("app/src/impl.atto", "pub fnc twice(int x): int { return x + x; }\npub " + BOX);
        put("app/src/lib.atto", "export pub fnc twice as double from './impl.atto';\nexport pub class Duo from './impl.atto';\n");
        assertEquals("42", run("import fnc double from './lib.atto';\n" + print("double(21)"), Map.of()));
        assertEquals("42", run("import class Duo from './lib.atto';\n" + print("new Duo(21).total()"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> run("import class double from './lib.atto';\n" + print("42"), Map.of()));
    }

    @Test
    void headerAloneSelectsTheDefaultNamespace() throws Exception {
        put("baz/.atto.pkg.toml", BAZ);
        put("baz/src/other.atto", "pub fnc one(): int { return 7; }\n");
        put("baz/src/root.atto", "// The public API.\nuse default namespace;\npub fnc one(): int { return 42; }\n");
        assertEquals("42", run(print("baz.one()")));
        put("baz/src/root.atto", "pub fnc one(): int { return 42; }\n");
        rejects(print("baz.one()"), "has no default namespace");
        // Tests do not count as a second source.
        Files.delete(temp.resolve("baz/src/other.atto"));
        put("baz/tests/one_test.atto", "pub fnc one(): int { return 7; }\n");
        assertEquals("42", run(print("baz.one()")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"use default namespace;", "/* a /* nested */ b */ use /* c */ default\n namespace ;",
            "// x\ruse default namespace;", "LONG"})
    void headersAreReadPastAnyComment(String header) throws Exception {
        put("baz/.atto.pkg.toml", BAZ);
        put("baz/src/other.atto", "/* use default namespace; */\npub fnc one(): int { return 7; }\n");
        put("baz/src/root.atto", (header.equals("LONG") ? "// x\n".repeat(20_000) + "\n".repeat(20_000)
                + "use default namespace;" : header) + "\npub fnc one(): int { return 42; }\n");
        assertEquals("42", run(print("baz.one()")));
    }

    @Test
    void namespaceSpreadOverFilesIsRefusedNotTruncated() throws Exception {
        put("baz/src/lib.atto", "use default namespace;\npub fnc one(): int { return 42; }\n");
        put("baz/src/more.atto", "/* also */ use default namespace;\npub fnc two(): int { return 2; }\n");
        rejects(print("baz.one()"), "E_PACKAGE_NAMESPACE_UNSUPPORTED");
    }

    @Test
    void environmentNeverChangesADependency() throws Exception {
        put("baz/src/lib.atto", "import fnc one from \"${PLACE}/one.atto\";\npub fnc go(): int { return one(); }\n");
        put("baz/src/one.atto", "pub fnc one(): int { return 42; }\n");
        put("ambient/one.atto", "pub fnc one(): int { return 7; }\n");
        String main = "import default as baz from pkg '@acme.bar.baz';\n" + print("baz.go()");
        assertThrows(IllegalArgumentException.class, () -> run(main, Map.of("PLACE", ".")));
        put("baz/src/lib.atto", "import fnc one from \"one\";\npub fnc go(): int { return one(); }\n");
        Map<String, String> ambient = Map.of("ORESLANG_PATH", temp.resolve("ambient").toString());
        assertThrows(IllegalArgumentException.class, () -> run(main, ambient));
        // The app itself still has its search path, so the refusal above is about the dependency.
        assertEquals("7", run("import fnc one from \"one\";\n" + print("one()"), ambient));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ambient", "../ambient"})
    void dependencyCannotConfigureItsWayOut(String folder) throws Exception {
        put("ambient/one.atto", "pub fnc one(): int { return 7; }\n");
        put("baz/.atto.pkg.toml", BAZ + "[namespaces]\ndefault = \"src/lib.atto\"\n[source]\nimport_paths = [\""
                + (folder.equals("ambient") ? temp.resolve("ambient").toString().replace("\\", "/") : folder) + "\"]\n");
        put("baz/src/lib.atto", "import fnc one from \"one\";\npub fnc go(): int { return one(); }\n");
        rejects(print("baz.go()"), "leaves package");
    }

    @Test
    void packageImportWithoutItsLinkerFails() {
        String source = "import default as baz from pkg '@acme.bar.baz';\npub fnc main(): int { return 42; }\n";
        var failure = assertThrows(IllegalArgumentException.class,
                () -> new IncrementalCompiler().compile(Map.of("main.atto", source)));
        assertTrue(failure.getMessage().contains("E_NAMESPACE_LINK_REQUIRED"), failure.getMessage());
        try (var context = IsolatePolicy.developer().restrictedContextBuilder(
                ExecutionProfile.serverJit(), Set.of()).build()) {
            assertThrows(RuntimeException.class, () -> context.eval(OresLanguage.ID, source));
        }
    }

    @Test
    void withoutAManifestThereAreNoPackages() throws Exception {
        put("loose/main.atto", "import default as baz from pkg '@acme.bar.baz';\npub fnc main(): int { return 42; }\n");
        var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(
                temp.resolve("loose/main.atto"), Map.of(), null, dev.oreslang.runtime.PermissionCheckMode.COMPILE));
        assertTrue(failure.getMessage().contains("E_PACKAGE_UNDECLARED"), failure.getMessage());
    }

    @Test
    void changingAReexportRechecksItsImporters() {
        Map<String, String> sources = new LinkedHashMap<>(Map.of(
                "main.atto", "import * as lib from './lib.atto';\npub fnc main(): int { return lib.go(); }\n",
                "lib.atto", "export pub fnc one as go from './impl.atto';\n",
                "impl.atto", "pub fnc one(): int { return 1; }\npub fnc text(): String { return \"x\"; }\n"));
        IncrementalCompiler compiler = new IncrementalCompiler();
        compiler.compile(sources);
        assertEquals(Set.of(), compiler.compile(sources).rebuiltUnits());
        sources.put("lib.atto", "export pub fnc text as go from './impl.atto';\n");
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(sources));
    }
}
