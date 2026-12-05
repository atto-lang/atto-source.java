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

final class AttoXPDeliveryGuestTest {
    @TempDir Path directory;
    private void execute(Path source, int expected) throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        // Exercise the canonical standalone Atto source profile, not the legacy parser.
        var policy = IsolatePolicy.developer();
        var result = LinkedProgramRunner.runStrictStandaloneAtto(source, policy,
            RuntimePermissions.fromCapabilities(policy.capabilities()),
            PermissionCheckMode.COMPILE, ExecutionProfile.serverJit(),
            Set.of(), Map.of(), null, stdout, stderr);
        assertEquals(expected, result.exitStatus(), "compiled guest: "+source+" stderr="+stderr);
    }
    @Test void exactScalarDeliveryAndMutants() throws Exception {
        Path path = Path.of("contracts/attoxp-delivery-v1/admission.atto");
        String source = Files.readString(path);
        execute(path,42);
        for (String name : new String[]{"live","permitted","actor_matches","generation_matches","revision_matches"}) {
            String needle = "flag("+name+")";
            assertEquals(source.indexOf(needle),source.lastIndexOf(needle));
            assertTrue(source.contains(needle));
            Path mutant = directory.resolve(name+".atto");
            Files.writeString(mutant,source.replace(needle,"1"));
            execute(mutant,1);
        }
    }
}
