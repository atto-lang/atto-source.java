package dev.oreslang.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Exact per-site counts; keys and counts equal atto-source.rs --coverage=full on the same source. */
@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class AttoCoverageV1CliTest {
    @TempDir Path dir;
    private String err;

    private int run(String source, String... extra) throws Exception {
        Path file = dir.resolve("p.atto");
        Files.writeString(file, source);
        String[] args = java.util.Arrays.copyOf(extra, extra.length + 1);
        args[extra.length] = file.toString();
        PrintStream out = System.out, priorErr = System.err;
        var errors = new ByteArrayOutputStream();
        try (var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
             var errorSink = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            System.setOut(sink);
            System.setErr(errorSink);
            return OresMain.exitStatusForArgs(args);
        } finally {
            System.setOut(out);
            System.setErr(priorErr);
            err = errors.toString(StandardCharsets.UTF_8);
        }
    }

    private int covered(String source) throws Exception {
        return run(source, "--coverage-map=" + dir.resolve("map.json"), "--coverage-run=" + dir.resolve("run.json"),
            "--coverage-unit=u.atto", "--coverage-test-id=t");
    }

    private String text(String name) throws Exception {
        return Files.readString(dir.resolve(name));
    }

    private Map<String, Integer> counts() throws Exception {
        var hits = Pattern.compile("\"hits\":\\[([0-9,]*)\\]").matcher(text("run.json"));
        assertTrue(hits.find());
        String[] values = hits.group(1).split(",");
        var sites = Pattern.compile("\"semantic_id\":\"u\\.atto::([^\"]+)\"").matcher(text("map.json"));
        Map<String, Integer> counts = new TreeMap<>();
        while (sites.find()) counts.put(sites.group(1), Integer.valueOf(values[counts.size()]));
        assertEquals(values.length, counts.size());
        return counts;
    }

    @Test
    void countsStatementsArmsAndLoopClausesOnEntry() throws Exception {
        // Two identical statements (t = t + 1) must keep separate counts.
        assertEquals(6, covered("""
            pub fnc main(): int {
              let int t = 0;
              for (let int i = 0; i < 4; i++) do
                if i eq 1 then continue; fi
                set t <- t + 1;
              done
              set t <- t + 1;
              while t < 6 do
                set t <- t + 2;
              done
              return t;
            }
            """), err);
        assertEquals(Map.ofEntries(
            Map.entry("main/0", 1),
            Map.entry("main/0/site/0", 1),   // let t
            Map.entry("main/0/site/1", 1),   // for
            Map.entry("main/0/site/2", 1),   // initializer
            Map.entry("main/0/site/3", 4),   // if
            Map.entry("main/0/site/4", 1),   // continue
            Map.entry("main/0/g1", 1),       // if arm
            Map.entry("main/0/coverage/7", 3), // no else
            Map.entry("main/0/site/5", 3),   // t = t + 1 in the loop
            Map.entry("main/0/site/6", 4),   // update, also after continue
            Map.entry("main/0/site/7", 1),   // t = t + 1 after it
            Map.entry("main/0/site/8", 1),   // while
            Map.entry("main/0/site/9", 1),
            Map.entry("main/0/site/10", 1)), counts());
        assertTrue(text("run.json").contains("\"passed\":true"));
        // atto-coverage.rs identifies a map by the digest of these exact bytes.
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(text("map.json").strip().getBytes(StandardCharsets.UTF_8)));
        assertTrue(text("run.json").contains("\"map_id\":\"" + digest + "\""), digest);
    }

    @Test
    void aTrappedRunIsRecordedAsFailed() throws Exception {
        assertEquals(1, covered("""
            fnc quotient(int n): int { return Integer.div_trunc(10, n); }
            pub fnc main(): int { return quotient(0); }
            """));
        assertTrue(text("run.json").contains("\"passed\":false"));
        assertEquals(1, counts().get("quotient/1/site/0"));
    }

    @Test
    void aProgramWithUnprobedCodeIsRefusedWithoutEvidence() throws Exception {
        String throwing = """
            fnc risky(): int throws(Error) { throw Error("x"); }
            pub fnc main(): int { try { return risky(); } catch (Error e) { return 3; } }
            """;
        assertEquals(1, covered(throwing));
        assertTrue(err.contains("E_COVERAGE_UNSUPPORTED"), err);
        assertFalse(Files.exists(dir.resolve("map.json")));
        assertFalse(Files.exists(dir.resolve("run.json")));
        assertEquals(2, run("pub fnc main(): int { return 0; }", "--coverage-map=" + dir.resolve("map.json")));
    }

    @Test
    void anOrdinaryRunAfterACoveredOneIsNotCounted() throws Exception {
        String source = "pub fnc main(): int { return 4; }\n";
        assertEquals(4, covered(source), err);
        String before = Files.readString(dir.resolve("run.json"));
        assertEquals(4, run(source));
        assertEquals(before, Files.readString(dir.resolve("run.json")));
    }
}
