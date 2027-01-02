package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A base method writes its object when an override in any file of the program does. */
final class ImportedOverrideWriteTest {
    private static final String COUNTER = """
            pub define class Counter as
              pub let int value = 1;
              pub bump(): int { return self.value + 0; }
              pub twice(): int { return self.bump() + self.bump(); }
            end
            """;
    private static final String NAMED = "import class Counter from \"./base.atto\";\n";
    private static final String READS = "pub bump(): int { return self.value + 1; }";
    private static final String WRITES = "pub bump(): int { self.value = 9; return self.value + 0; }";

    private static String derived(String imports, String base, String method) {
        return imports + "pub define class Writer extends " + base + " as\n  " + method + "\nend\n";
    }

    private static String reader(String imports, String base, String method) {
        return imports + "pub fnc poke(borrow " + base + " c): int { return c." + method + "(); }\n";
    }

    /** {@code pairs} is name, source, name, source... */
    private static List<String[]> units(String... pairs) {
        List<String[]> units = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) units.add(new String[] {pairs[i], pairs[i + 1]});
        return units;
    }

    private static Map<String, String> map(List<String[]> units) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String[] unit : units) map.put(unit[0], unit[1]);
        return map;
    }

    private static void links(String... pairs) {
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(map(units(pairs))));
    }

    /** Rejected in every rotation of the unit order, with {@code messages} in the diagnostic. */
    private static void rejects(List<String> messages, String... pairs) {
        List<String[]> units = units(pairs);
        for (int i = 0; i < units.size(); i++) {
            Map<String, String> build = map(units);
            assertRejected(messages, () -> new IncrementalCompiler().compile(build));
            Collections.rotate(units, 1);
        }
    }

    private static void assertRejected(List<String> messages, org.junit.jupiter.api.function.Executable build) {
        String failure = String.valueOf(assertThrows(Throwable.class, build).getMessage());
        assertTrue(failure.contains("E_MUTABILITY"), failure);
        for (String message : messages) assertTrue(failure.contains(message), failure);
    }

    @Test
    void aReadOnlyCallerNeedNotImportTheOverride() {
        for (String method : List.of("bump", "twice")) {
            String caller = reader(NAMED, "Counter", method);
            links("base.atto", COUNTER, "reader.atto", caller, "derived.atto", derived(NAMED, "Counter", READS));
            rejects(List.of("'" + method + "'", "immutable borrow 'c'"), "base.atto", COUNTER,
                    "reader.atto", caller, "derived.atto", derived(NAMED, "Counter", WRITES));
        }
    }

    @Test
    void aWritableCallerIsAccepted() {
        links("base.atto", COUNTER, "derived.atto", derived(NAMED, "Counter", WRITES), "caller.atto",
                NAMED + "pub fnc poke(borrow mut Counter c): int { return c.twice(); }\n");
    }

    @Test
    void everyImportFormAgrees() {
        String star = "import * as b from \"./base.atto\";\n";
        String module = "import module lib from \"./base.atto\";\n";
        String inModule = "define pub module lib as\n" + COUNTER + "end\n";
        for (String[] form : new String[][] {{star, "b.Counter", COUNTER}, {module, "lib.Counter", inModule}}) {
            String caller = reader(form[0], form[1], "bump");
            links("base.atto", form[2], "reader.atto", caller, "derived.atto", derived(form[0], form[1], READS));
            rejects(List.of("immutable borrow 'c'"), "base.atto", form[2], "reader.atto", caller,
                    "derived.atto", derived(form[0], form[1], WRITES));
        }
        // One file names the class directly, the other through a namespace.
        rejects(List.of("immutable borrow 'c'"), "base.atto", COUNTER, "reader.atto", reader(star, "b.Counter", "bump"),
                "derived.atto", derived(NAMED, "Counter", WRITES));
    }

    @Test
    void theFileThatDeclaresTheBaseIsCheckedToo() {
        String base = COUNTER + reader("", "Counter", "bump");
        links("base.atto", base, "derived.atto", derived(NAMED, "Counter", READS));
        rejects(List.of("immutable borrow 'c'"), "base.atto", base, "derived.atto", derived(NAMED, "Counter", WRITES));
    }

    @Test
    void aReadOnlySlotTwoFilesAwayRejectsTheOverrideItself() {
        String top = COUNTER.replace("bump(): int", "bump(self): int");
        String middle = derived(NAMED, "Counter", READS);
        String bottom = NAMED + "import class Writer from \"./middle.atto\";\ndefine class Last extends Writer as\n  "
                + WRITES + "\nend\n";
        links("base.atto", top, "middle.atto", middle, "bottom.atto", bottom.replace(WRITES, READS));
        rejects(List.of("'Last.bump' writes its object", "'Counter.bump'"),
                "base.atto", top, "middle.atto", middle, "bottom.atto", bottom);
    }

    @Test
    void editingOnlyTheOverrideRechecksUnchangedFiles() {
        for (boolean inBase : new boolean[] {true, false}) {
            Map<String, String> build = map(units(
                    "base.atto", inBase ? COUNTER + reader("", "Counter", "bump") : COUNTER,
                    "reader.atto", inBase ? NAMED + "pub fnc one(): int { return 1; }\n"
                            : reader(NAMED, "Counter", "bump"),
                    "derived.atto", derived(NAMED, "Counter", READS)));
            IncrementalCompiler compiler = new IncrementalCompiler();
            assertDoesNotThrow(() -> compiler.compile(build));
            build.put("derived.atto", derived(NAMED, "Counter", WRITES));
            assertRejected(List.of("immutable borrow 'c'"), () -> compiler.compile(build));
            build.put("derived.atto", derived(NAMED, "Counter", READS));
            assertDoesNotThrow(() -> compiler.compile(build));
        }
    }
}
