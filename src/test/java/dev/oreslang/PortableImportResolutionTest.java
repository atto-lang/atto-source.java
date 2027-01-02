package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Imports that must mean the same thing on every platform. */
final class PortableImportResolutionTest {
    private static final String MANIFEST = "[package]\nname = \"app\"\nversion = \"1.0.0\"\n";
    private static final String LIB = "pub fnc twice(int x): int { return x + x; }\n";
    @TempDir Path temp;
    private Path app;

    @BeforeEach
    void project() throws Exception {
        app = Files.createDirectories(temp.resolve("app"));
        put("app/.atto.pkg.toml", MANIFEST);
        put("app/src/lib.atto", LIB);
        put("app/src/deep/lib.atto", LIB);
        put("app/shared/lib.atto", LIB);
    }

    private void put(String name, String text) throws Exception {
        Path path = temp.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private String run(String imports, String call) throws Exception {
        put("app/src/main.atto", imports
                + "\npub routine main(): void { stdio.stdout.write(" + call + "); }\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(app.resolve("src/main.atto"), IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    private void rejects(String source, String reason) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> run("import fnc twice from \"" + source + "\";", "twice(21)"), source);
        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import namespace math from \"./lib.atto\";", "import ns math from \"./lib.atto\";",
            "import math from './lib';", "import * as math from \"./lib.atto\";",
            "import namespace other as math from \"./lib.atto\";",
            "import namespace math from \"+src/lib.atto\";", "import math from \"+/shared/lib\";"})
    void everyNamespaceFormBindsAFile(String imports) throws Exception {
        assertEquals("42", run(imports, "math.twice(21)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import namespace num from core.num;", "import ns num from core.num;",
            "import num from \"core.num\";", "import core.num;",
            "import module num from \"atto.core/num\";"})
    void everyLibraryFormBindsTheSameUnit(String imports) throws Exception {
        assertEquals("42", run(imports, "num.max(42, 7)"));
    }

    @Test
    void libraryAliasesReplaceTheUnitName() throws Exception {
        assertEquals("42", run("import namespace num as n from core.num;", "n.max(42, 7)"));
        assertEquals("42", run("import core.num as n;", "n.max(42, 7)"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import core.num as n;", "num.max(42, 7)"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import namespace mem from core.num;", "42"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import namespace nope from core.nope;", "42"));
    }

    /** Before `from`, actor is a kind of declaration. After it, actor is the fourth library layer. */
    @ParameterizedTest
    @ValueSource(strings = {
            "import fnc actor_should_restart from actor.policy;", "import fnc actor_should_restart from \"actor.policy\";",
            "import fnc actor_should_restart from \"atto.actor/policy\";"})
    void actorUnitsHaveDottedNames(String imports) throws Exception {
        assertEquals("true", run(imports, "actor_should_restart(1, true)"));
    }

    @Test
    void unknownActorUnitsNeverBecomeFiles() throws Exception {
        put("app/src/actor.nope.atto", LIB);
        assertThrows(IllegalArgumentException.class, () -> run("import fnc twice from actor.nope;", "twice(21)"));
        assertThrows(IllegalArgumentException.class, () -> run("import fnc twice from \"actor.nope\";", "twice(21)"));
    }

    @Test
    void aPartOfALibraryNameMayBeAKeyword() throws Exception {
        assertEquals("64", run("import fnc int_value_bits from core.types;", "int_value_bits()"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import fnc int_value_bits from core.Types;", "int_value_bits()"));
    }

    @Test
    void projectFilesNeverReplaceALibraryUnit() throws Exception {
        String planted = "pub fnc max(int a, int b): int { return 7; }\n";
        put("app/core/num.atto", planted);
        put("app/src/core/num.atto", planted);
        put("app/src/core.num.atto", planted);
        assertEquals("42", run("import namespace num from core.num;", "num.max(42, 7)"));
    }

    @Test
    void functionAliasIsCallableByItsAlias() throws Exception {
        assertEquals("42", run("import fnc twice as dbl from \"./lib.atto\";", "dbl(21)"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import fnc twice as dbl from \"./lib.atto\";", "twice(21)"));
        assertThrows(IllegalArgumentException.class,
                () -> run("import fnc twice as dbl from \"./lib.atto\";", "dbl(\"21\")"));
    }

    @Test
    void localFunctionOutranksAnUnaliasedImport() throws Exception {
        String source = "import fnc twice from \"./lib.atto\";\nfnc twice(int x): int { return x; }";
        assertEquals("21", run(source, "twice(21)"));
        assertEquals("42", run(source, "imports::twice(21)"));
    }

    @Test
    void explicitAliasCollidesWithALocalFunction() {
        assertThrows(IllegalArgumentException.class, () -> run(
                "import fnc twice as dbl from \"./lib.atto\";\nfnc dbl(int x): int { return x; }",
                "dbl(21)"));
    }

    @Test
    void letterCaseMustMatchTheDiskOnEveryPlatform() {
        // A case-insensitive disk finds the file and must refuse the spelling;
        // a case-sensitive one never finds it. Both reject.
        for (String source : new String[] {"./Lib.atto", "./Lib", "./Deep/lib.atto", "+src/Lib.atto", "+Shared/lib"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> run("import fnc twice from \"" + source + "\";", "twice(21)"), source);
        }
    }

    @Test
    void parentSegmentsStillFold() throws Exception {
        assertEquals("42", run("import fnc twice from \"./deep/../lib.atto\";", "twice(21)"));
        assertEquals("42", run("import fnc twice from \"../shared/lib.atto\";", "twice(21)"));
    }

    @Test
    void relativeImportsStayInsideTheirPackage() throws Exception {
        put("outside/lib.atto", LIB);
        rejects("../../outside/lib.atto", "escapes physical package root");
        Files.createSymbolicLink(app.resolve("src/link"), temp.resolve("outside"));
        rejects("./link/lib.atto", "escapes physical package root");
    }

    @Test
    void nestedPackagesNeedAPackageImport() throws Exception {
        put("app/src/dep/lib.atto", LIB);
        put("app/src/dep/.atto.pkg.toml", MANIFEST);
        rejects("./dep/lib.atto", "nested package boundary");
        rejects("+src/dep/lib.atto", "nested package boundary");
    }

    @Test
    void hostSpecificPathsAreRejected() {
        rejects(app.resolve("src/lib.atto").toString().replace("\\", "/"), "not portable");
        assertThrows(IllegalArgumentException.class,
                () -> run("import fnc twice from \".\\\\deep\\\\lib.atto\";", "twice(21)"));
    }
}
