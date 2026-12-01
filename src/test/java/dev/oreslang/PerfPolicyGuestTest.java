package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class PerfPolicyGuestTest {
    @TempDir Path scratch;
    private record Operation(String name, int arity, boolean boolResult) {}
    private record Vector(int row, String[] args, String expected) {}
    private static final Map<String, Operation> OPS = Map.of(
        "sample", new Operation("perf_should_sample", 2, true),
        "probe", new Operation("perf_valid_probe", 1, true),
        "duration", new Operation("perf_duration_ns", 2, false),
        "admit", new Operation("perf_can_record", 3, true),
        "drop", new Operation("perf_next_dropped", 1, false));

    private static String blob(byte[] bytes) throws Exception {
        var hash = MessageDigest.getInstance("SHA-1");
        hash.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(hash.digest(bytes));
    }
    private static String scalar(String value) {
        if (value.equals("true") || value.equals("false")) return value;
        if (value.equals("-9223372036854775808")) return "(-9223372036854775807 - 1)";
        return Long.toString(Long.parseLong(value));
    }
    private static String originalFunction(String policy, String name) {
        int start = policy.indexOf("pub fnc " + name + "(");
        assertTrue(start >= 0, "missing policy function " + name);
        int end = policy.indexOf("\n  }", start);
        assertTrue(end > start, "missing function end " + name);
        return policy.substring(start, end + 4);
    }
    @Test
    void allCanonicalPolicyGroupsExecute() throws Exception {
        byte[] vectors;
        try (var in = getClass().getResourceAsStream("/atto/perf-policy/vectors.tsv")) {
            assertNotNull(in);
            vectors = in.readAllBytes();
        }
        assertEquals("e9d2de3d6cd75bd3ead08c4b3e29c99b0bcc34b7", blob(vectors));
        byte[] policyBytes = Files.readAllBytes(Path.of("library/core/perf_policy.atto"));
        assertEquals("dd041f310ce8724c1e314f0ebb836a693763cd4c", blob(policyBytes));
        String policy = new String(policyBytes, StandardCharsets.UTF_8);
        var groups = new LinkedHashMap<String, List<Vector>>();
        var seen = new HashSet<String>();
        int row = 0;
        for (String line : new String(vectors, StandardCharsets.UTF_8).split("\\R")) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("\\|", -1);
            assertEquals(3, f.length, line);
            Operation op = OPS.get(f[0]);
            assertNotNull(op, line);
            assertTrue(seen.add(f[0] + "|" + f[1]), "duplicate " + line);
            String[] args = f[1].split(",", -1);
            assertEquals(op.arity(), args.length, line);
            assertEquals(op.boolResult(), f[2].equals("true") || f[2].equals("false"), line);
            groups.computeIfAbsent(f[0], key -> new ArrayList<>()).add(new Vector(++row, args, f[2]));
        }
        assertEquals(53, row);
        assertEquals(OPS.keySet(), groups.keySet());
        var checks = new ArrayList<Executable>();
        groups.forEach((name, rows) -> checks.add(() -> executeGroup(name, rows, policy)));
        assertAll("five independent JVM scalar guest groups", checks);
    }
    private void executeGroup(String name, List<Vector> rows, String policy) throws Exception {
        Operation op = OPS.get(name);
        var source = new StringBuilder(originalFunction(policy, op.name()));
        source.append("\npub fnc perf_fixture(): int {\n");
        for (Vector v : rows) {
            String call = op.name() + "(" + String.join(", ", Arrays.stream(v.args()).map(PerfPolicyGuestTest::scalar).toList()) + ")";
            String good = op.boolResult()
                    ? (v.expected().equals("true") ? call : "!(" + call + ")")
                    : "(" + call + ") eq " + scalar(v.expected());
            source.append("  if !(").append(good).append(") then return ").append(100 + v.row()).append("; fi\n");
        }
        source.append("  return 42;\n}\npub routine main(): void { stdio.stdout.println(perf_fixture()); return; }\n");
        Path entry = Files.createDirectory(scratch.resolve(name)).resolve("main.atto");
        Files.writeString(entry, source);
        assertEquals(1, LinkedProgramRunner.validate(entry, Map.of()).units().size());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals(1, result.units().size());
        assertEquals("42\n", out.toString(StandardCharsets.UTF_8),
                name + " (100 + row number identifies failure); stderr=" + err.toString(StandardCharsets.UTF_8));
        System.out.println("PERF_POLICY_GUEST_EXECUTED backend=java group=" + name + " vectors=" + rows.size());
    }
}
