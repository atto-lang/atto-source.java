package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Coverage counted by the compiled class file itself, with no evaluator. */
final class StaticNominalAotCoverageTest {
    @TempDir Path dir;
    private int builds;

    private record Covered(int status, Map<String, Integer> counts, String map, String run) {}

    private Path source(String text) throws Exception {
        return Files.writeString(dir.resolve("p" + builds++ + ".atto"), text);
    }

    private Path classes(Path entry) { return dir.resolve(entry.getFileName() + ".classes"); }
    private Path map(Path entry) { return dir.resolve(entry.getFileName() + ".map.json"); }
    private Path run(Path entry) { return dir.resolve(entry.getFileName() + ".run.json"); }

    private StaticNominalAotCompiler.Generated build(Path entry) throws Exception {
        return StaticNominalAotCompiler.compileExecutableWithCoverage(entry, Map.of(), "u.atto", classes(entry), map(entry));
    }

    private int execute(Path entry, String name, Path map) throws Exception {
        try (var loader = new URLClassLoader(new URL[]{classes(entry).toUri().toURL()}, getClass().getClassLoader())) {
            return (int) loader.loadClass(name).getMethod("runCovered", String[].class)
                .invoke(null, (Object) new String[] {map.toString(), run(entry).toString(), "t"});
        }
    }

    private Map<String, Integer> counts(Path entry) throws Exception {
        var hits = Pattern.compile("\"hits\":\\[([0-9,]*)\\]").matcher(Files.readString(run(entry)));
        assertTrue(hits.find());
        String[] values = hits.group(1).split(",");
        var sites = Pattern.compile("\"semantic_id\":\"u\\.atto::([^\"]+)\"").matcher(Files.readString(map(entry)));
        Map<String, Integer> counts = new TreeMap<>();
        while (sites.find()) counts.put(sites.group(1), Integer.valueOf(values[counts.size()]));
        assertEquals(values.length, counts.size());
        return counts;
    }

    private Covered covered(String text) throws Exception {
        Path entry = source(text);
        int status = execute(entry, build(entry).binaryName(), map(entry));
        return new Covered(status, counts(entry), Files.readString(map(entry)), Files.readString(run(entry)));
    }

    @Test
    void countsStatementsArmsLoopClausesAndTheMissingElse() throws Exception {
        Covered covered = covered("""
            pub fnc main(): int {
              let int t = 0;
              for (let int i = 0; i < 4; i++) do
                if i eq 1 do continue; fi
                set t <- t + 1;
              done
              set t <- t + 1;
              return t;
            }
            """);
        assertEquals(4, covered.status);
        assertEquals(Map.ofEntries(
            Map.entry("main/0", 1),
            Map.entry("main/0/site/0", 1),     // let t
            Map.entry("main/0/site/1", 1),     // for
            Map.entry("main/0/site/2", 1),     // initializer
            Map.entry("main/0/site/3", 4),     // if
            Map.entry("main/0/site/4", 1),     // continue
            Map.entry("main/0/g1", 1),         // if arm
            Map.entry("main/0/coverage/7", 3), // no else
            Map.entry("main/0/site/5", 3),     // t = t + 1 in the loop
            Map.entry("main/0/site/6", 4),     // update, also after continue
            Map.entry("main/0/site/7", 1),     // the same text after the loop
            Map.entry("main/0/site/8", 1)), covered.counts);
        assertTrue(covered.map.contains("\"target\":\"jvm-classfile\""));
        assertTrue(covered.run.contains("\"passed\":true"));
        assertTrue(covered.run.contains("\"map_id\":\"" + dev.oreslang.runtime.AttoCoverageCountersV1.sha256(covered.map) + "\""));
    }

    @Test
    void aSelfTailCallCountsEveryEntryAndAnUnreachedFunctionStaysAtZero() throws Exception {
        Covered covered = covered("""
            fnc down(int n, int acc): int {
              if n eq 0 do return acc; elif n eq 2 do return down(n - 1, acc + 10); else return down(n - 1, acc + 1); fi
            }
            fnc unused(): int { return 9; }
            pub fnc main(): int { return down(4, 0); }
            """);
        assertEquals(13, covered.status);
        assertEquals(5, covered.counts.get("down/2"));
        assertEquals(1, covered.counts.get("down/2/g0"));
        assertEquals(1, covered.counts.get("down/2/g1"));
        assertEquals(3, covered.counts.get("down/2/g2"));
        assertEquals(0, covered.counts.get("unused/0"));
        assertEquals(0, covered.counts.get("unused/0/site/0"));
    }

    @Test
    void aFailedRunIsRecordedAndStillFails() throws Exception {
        Path entry = source("""
            fnc big(int n): int { return n * 9223372036854775807; }
            pub fnc main(): int { return big(2); }
            """);
        String name = build(entry).binaryName();
        var failure = assertThrows(InvocationTargetException.class, () -> execute(entry, name, map(entry)));
        assertInstanceOf(dev.oreslang.runtime.GuestOrdinaryThrow.class, failure.getCause());
        assertTrue(Files.readString(run(entry)).contains("\"passed\":false"));
        assertEquals(1, counts(entry).get("big/1/site/0"));
    }

    @Test
    void aMapOfAnotherProgramIsRefusedBeforeTheGuestStarts() throws Exception {
        Path first = source("pub fnc main(): int { return 1; }"), second = source("pub fnc main(): int { return 2; }");
        String name = build(first).binaryName();
        build(second);
        var failure = assertThrows(InvocationTargetException.class, () -> execute(first, name, map(second)));
        assertTrue(failure.getCause().getMessage().contains("E_COVERAGE_MAP"), failure.getCause()::toString);
        assertFalse(Files.exists(run(first)));
    }

    @Test
    void codeWithoutProbesIsRefusedAndNothingIsWritten() throws Exception {
        Path entry = source("""
            define class Box as pub let int value = 21; end
            pub fnc main(): int { val Box b = new Box(); return b.value; }
            """);
        StaticNominalAotCompiler.compileExecutable(entry, Map.of(), dir.resolve("ordinary"));
        var refusal = assertThrows(IllegalArgumentException.class, () -> build(entry));
        assertTrue(refusal.getMessage().contains("E_COVERAGE_UNSUPPORTED"), refusal::toString);
        assertFalse(Files.exists(classes(entry)));
        assertFalse(Files.exists(map(entry)));
    }

    @Test
    void anOrdinaryBuildHasNoTraceOfCoverage() throws Exception {
        Path entry = source("pub fnc main(): int { if 1 < 2 do return 3; fi return 4; }");
        String before = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), dir.resolve("before")).javaSource();
        build(entry);
        String after = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), dir.resolve("after")).javaSource();
        assertEquals(before, after);
        assertFalse(before.toLowerCase(java.util.Locale.ROOT).contains("cover"));
    }

    @Test
    void codeThatCanNeverRunStaysInTheMapAtZero() throws Exception {
        Covered covered = covered("""
            fnc down(int n): void { if n > 0 do return down(n - 1); fi }
            pub fnc main(): int { down(3); return 7; val x = 2; }
            """);
        assertEquals(7, covered.status);
        assertEquals(4, covered.counts.get("down/1"));
        assertEquals(3, covered.counts.get("down/1/g0"));
        assertEquals(1, covered.counts.get("main/0/site/1"));
        assertEquals(0, covered.counts.get("main/0/site/2"));
    }
}
