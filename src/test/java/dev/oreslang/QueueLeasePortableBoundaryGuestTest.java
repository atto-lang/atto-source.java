package dev.oreslang;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.RuntimePermissions;
import dev.oreslang.runtime.PermissionCheckMode;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class QueueLeasePortableBoundaryGuestTest {
    @Test void portableBoundaries(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
        Path directory = Path.of("target", "queue-lease-portable");
        if (!Files.exists(directory)) {
            directory = temp.resolve("queue-lease-portable");
            var node = new ProcessBuilder("node", "contracts/queue-delivery-v1/materialize-boundaries.mjs",
                    directory.toString()).redirectErrorStream(true).start();
            String log = new String(node.getInputStream().readAllBytes());
            assertEquals(0, node.waitFor(), log);
        }
        var rows = Files.readAllLines(directory.resolve("expected.tsv"));
        assertEquals(24, rows.size());
        Set<String> names = new HashSet<>();
        int baseline = 0, controls = 0;
        for (String row : rows) {
            String[] fields = row.split("\\t", -1);
            assertEquals(2, fields.length);
            String name = fields[0];
            assertTrue(name.matches("(clock_ok|claim_allowed|complete_allowed|renew_allowed)-[0-6](-wrong-oracle)?\\.atto"), name);
            assertTrue(names.add(name), name);
            boolean control = name.endsWith("-wrong-oracle.atto");
            assertEquals(control ? "1" : "42", fields[1], name);
            Path source = directory.resolve(name);
            assertTrue(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS), name);
            var stdout = new ByteArrayOutputStream();
            var stderr = new ByteArrayOutputStream();
            var policy = IsolatePolicy.developer();
            var result = LinkedProgramRunner.runStrictStandaloneAtto(source, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()),
                PermissionCheckMode.COMPILE, ExecutionProfile.serverJit(),
                Set.of(), Map.of(), null, stdout, stderr);
            assertEquals(control ? 1 : 42, result.exitStatus(), name + " stderr=" + stderr);
            assertEquals(0, stdout.size(), name + " unexpected stdout");
            assertEquals(0, stderr.size(), name + " unexpected stderr");
            if (control) controls++; else baseline++;
        }
        assertEquals(20, baseline);
        assertEquals(4, controls);
        try (var files = Files.list(directory)) {
            assertEquals(25L, files.count(), "unexpected corpus file inventory");
        }
        System.out.println("QUEUE_LEASE_JAVA_BOUNDARY_PASS cases=140 admitted=51 guests=20 wrong_oracle_controls=4");
    }
}
