package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Constants of other files (atto-spec constant-imports-v1). */
class FileConstantImportTest {
    private static final String LIMITS = """
            define pub const int most = 20;
            define const int shared = 2;
            internal define const int own = 3;
            define pub const String name = "limits";
            pub fnc size(): int { return own; }
            define pub module Deep as define pub const int level = 4; define const int secret = 5; end
            """;

    @TempDir Path temp;

    private String run(Map<String, String> files, String main) throws Exception {
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = temp.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
        Path entry = Files.writeString(temp.resolve("main.atto"), main);
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8).strip();
    }

    private static String main(String imports, String value) {
        return imports + "\npub fnc main(): void { stdio.println(" + value + "); }\n";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "const most, shared as two | most + two | 22",
        "consts most, shared | most + shared | 22",
        "const most as m | m | 20",
        "namespace l | l.most + l.shared + l.size() | 25",
        "namespace l | l.Deep.level | 4",
        "module Deep | Deep.level | 4",
        "const name | name.length | 6"})
    void aConstantOfAnotherFileIsUsed(String selected, String value, String expected) throws Exception {
        assertEquals(expected, run(Map.of("limits.atto", LIMITS),
                main("import " + selected + " from \"./limits.atto\";", value)));
    }

    @Test void aConstantIsMadeOfImportedOnes() throws Exception {
        assertEquals("21", run(Map.of("limits.atto", LIMITS), main("import namespace l from \"./limits.atto\";\n"
                + "define const int more = l.most + 1;", "more")));
    }

    @Test void aConstantIsPublishedAgain() throws Exception {
        Map<String, String> files = Map.of("deep/limits.atto", LIMITS,
                "api/all.atto", "export pub const most, name as title from \"../deep/limits.atto\";",
                "api/line.atto", "define const int seven = 7; export pub const seven;");
        assertEquals("53", run(files, main("import const most, title from \"./api/all.atto\";\n"
                + "import const seven from \"./api/line.atto\";\nimport namespace api from \"./api/all.atto\";",
                "most + title.length + seven + api.most")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "const own | own | E_PRIVATE: private const own",
        "namespace l | l.own | E_PRIVATE",
        "namespace l | l.Deep.secret | E_PRIVATE",
        "const size | 1 | E_IMPORT_KIND",
        "fnc most | 1 | E_IMPORT_KIND",
        "class most | 1 | E_IMPORT_KIND",
        "const none | 1 | E_UNBOUND",
        "const most as a, shared as a | 1 | E_LINK_DUP_BINDING"})
    void aWrongImportIsRefused(String selected, String value, String code) {
        refused(code, "limits.atto", "import " + selected + " from \"./limits.atto\";", value);
    }

    @Test void onlyAPublicConstantLeavesItsNamespace() {
        refused("E_PRIVATE: private const shared", "deep/limits.atto",
                "import const shared from \"./deep/limits.atto\";", "shared");
        refused("most", "limits.atto", "", "most");
        refused("E_DUPLICATE", "limits.atto",
                "import const most from \"./limits.atto\"; define const int most = 1;", "most");
    }

    @Test void anImportedConstantIsNoPlace() {
        for (String write : new String[] {"import const most from \"./limits.atto\"; | most",
                "import namespace l from \"./limits.atto\"; | l.most"}) {
            String[] part = write.split(" \\| ");
            String source = part[0] + "\npub fnc main(): int { set " + part[1] + " <- 1; return 1; }";
            String message = message(Map.of("limits.atto", LIMITS, "main.atto", source));
            assertTrue(message.contains("E_ASSIGN_CONST"), message);
        }
    }

    @Test void aCycleBetweenFilesIsRefused() {
        String message = message(Map.of(
                "a.atto", "import const b from \"./b.atto\"; define pub const int a = b + 1;",
                "b.atto", "import const a from \"./a.atto\"; define pub const int b = a + 1;"));
        assertTrue(message.contains("E_CONST_CYCLE"), message);
    }

    @Test void aFileIsCheckedAgainWhenAnImportedValueChanges() {
        var compiler = new IncrementalCompiler();
        Map<String, String> files = new HashMap<>(Map.of(
                "base.atto", "define pub const int base = 1;",
                "limits.atto", "import const base from \"./base.atto\"; define pub const int most = base * 10;",
                "main.atto", "import const most from \"./limits.atto\"; pub fnc main(): int { return most; }",
                "other.atto", "pub fnc other(): int { return 1; }"));
        compiler.compileStrictAtto(files);
        assertEquals(Set.of(), compiler.compileStrictAtto(files).rebuiltUnits());
        files.put("base.atto", "define pub const int base = 2;");
        var changed = compiler.compileStrictAtto(files);
        assertEquals(Set.of("base.atto", "limits.atto", "main.atto"), changed.rebuiltUnits());
        assertTrue(changed.units().get("main.atto").toString().contains("20"));
    }

    private static void refused(String code, String file, String imports, String value) {
        String message = message(Map.of(file, LIMITS, "main.atto",
                imports + "\npub fnc main(): int { return " + value + "; }"));
        assertTrue(message.contains(code), code + " expected for " + imports + "\n" + message);
    }

    private static String message(Map<String, String> files) {
        return String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> new IncrementalCompiler().compileStrictAtto(files), files.toString()).getMessage());
    }
}
