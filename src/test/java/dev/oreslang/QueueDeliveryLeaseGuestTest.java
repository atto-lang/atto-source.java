package dev.oreslang;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.RuntimePermissions;
import dev.oreslang.runtime.PermissionCheckMode;
import java.util.Map;
import java.util.Set;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
final class QueueDeliveryLeaseGuestTest {
    @TempDir Path directory;
    private void execute(Path source, int expected) throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        var policy = IsolatePolicy.developer();
        var result = LinkedProgramRunner.runStrictStandaloneAtto(source, policy,
            RuntimePermissions.fromCapabilities(policy.capabilities()),
            PermissionCheckMode.COMPILE, ExecutionProfile.serverJit(),
            Set.of(), Map.of(), null, stdout, stderr);
        assertEquals(expected, result.exitStatus(), "compiled guest: "+source+" stderr="+stderr);
    }
    @Test void guardsAndMutants() throws Exception {
        Path path=Path.of("contracts/queue-delivery-v1/lease-guards.atto");
        String source=Files.readString(path);
        execute(path,42);
        String[][] pairs={{"if now < watermark { return 0; }","if now < 0 - 1 { return 0; }"},{"if deadline > now { return 0; }","if deadline > now + 1 { return 0; }"},{"if now < deadline {","if now < deadline + 1 {"},{"if token eq epoch {","if token > 0 {"},{"if deadline < proposed { return 1; }","if deadline < proposed + 1 { return 1; }"}};
        int i=0;
        for (String[] pair:pairs) {
            assertTrue(source.contains(pair[0]));
            assertEquals(source.indexOf(pair[0]),source.lastIndexOf(pair[0]));
            Path mutant=directory.resolve("mutant-"+i++ +".atto");
            Files.writeString(mutant,source.replace(pair[0],pair[1]));
            execute(mutant,1);
        }
    }
}
