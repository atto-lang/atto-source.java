package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.stdlib.CoreLibrarySources;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Programs import every file of vendor/atto-stdlib/lock.json by its name in atto-common-source. */
final class SharedLibraryImportTest {
    private static final List<String> UNSUPPORTED = List.of(
            // A function that takes an object may not call its methods when its class is generic.
            "alloc/box", "alloc/policy/vec",
            // Units of measure do not exist in this compiler.
            "core/measure");

    /**
     * Imported by class or function name only: methods outside their class, an import
     * of a module with the file's own name, and a name that is a word of the import syntax.
     */
    private static final List<String> NOT_A_MODULE = List.of(
            "actor/code_lease", "actor/deployment", "alloc/reactive", "core/types");

    private static final Pattern DECLARATION =
            Pattern.compile("(?m)^(?:pub define class|define pub class|pub fnc) (\\w+)");
    private static final Pattern MODULE = Pattern.compile("(?m)^(?:pub )?define (?:pub )?module (\\w+)");

    @TempDir Path folder;

    private void check(String source) throws Exception {
        Path main = folder.resolve("main.atto");
        Files.writeString(main, source);
        LinkedProgramRunner.validate(main, Map.of());
    }

    @Test
    void everyLockedFileCanBeImported() throws Exception {
        Map<String, String> refused = new TreeMap<>();
        for (String name : CoreLibrarySources.sharedUnitNames()) {
            // An older module of this compiler has the same name.
            if (!CoreLibrarySources.isLayeredLibraryImport("atto." + name)) continue;
            String text = Files.readString(Path.of("vendor/atto-stdlib/upstream/stdlib", name + ".atto"));
            var module = MODULE.matcher(text);
            String file = name.substring(name.lastIndexOf('/') + 1);
            String selected = "module " + (module.find() ? module.group(1) : file) + " as library";
            if (text.contains("\npub extension ")) selected = "extension";
            if (NOT_A_MODULE.contains(name)) {
                var declared = DECLARATION.matcher(text);
                assertTrue(declared.find(), name);
                selected = (declared.group().contains("class") ? "class " : "fnc ") + declared.group(1);
            }
            try {
                check("import " + selected + " from \"atto." + name + "\";\npub fnc main(): int { return 42; }\n");
            } catch (RuntimeException error) {
                refused.put(name, String.valueOf(error.getMessage()));
            }
        }
        assertTrue(CoreLibrarySources.sharedUnitNames().size() > 150);
        assertEquals(UNSUPPORTED, List.copyOf(refused.keySet()), refused::toString);
    }

    @Test
    void nestedFilesAndOlderImportNamesSelectTheSharedFile() {
        var unit = CoreLibrarySources.libraryUnit("atto.core/net/tcp_policy");
        assertEquals("@atto.core/net/tcp_policy.atto", unit.unitId());
        assertEquals(unit, CoreLibrarySources.libraryUnit("core/net/tcp_policy.atto"));
        assertEquals(CoreLibrarySources.Layer.ACTOR,
                CoreLibrarySources.libraryUnit("atto.actor/deployment").layer());
        for (String name : List.of("math", "hash", "error", "borrow_admission")) {
            assertEquals(CoreLibrarySources.libraryUnit("atto.core/" + name),
                    CoreLibrarySources.libraryUnit("ores.core/" + name));
        }
    }

    @Test
    void unknownNamesAreRefused() {
        for (String name : List.of("atto.core/missing", "atto.alloc/../core/num", "atto.core/net/",
                "atto.core/net", "atto.actor/missing", "atto.alloc/core/math")) {
            assertThrows(IllegalArgumentException.class,
                    () -> check("import module num from \"" + name + "\";\npub fnc main(): int { return 42; }\n"), name);
        }
    }

    /** An older module of this compiler is std/compute. */
    @Test
    void sharedComputeFunctionsRun() throws Exception {
        assertEquals("true|false|3", LinkedGuest.run("""
                import fnc compute_alignment_valid from std.compute;
                import fnc compute_groups_for_axis from "atto.std/compute";
                pub fnc main(): void {
                  stdio.stdout.write(compute_alignment_valid(64));
                  stdio.stdout.write("|");
                  stdio.stdout.write(compute_alignment_valid(48));
                  stdio.stdout.write("|");
                  stdio.stdout.write(compute_groups_for_axis(24, 8));
                }
                """));
    }
}
