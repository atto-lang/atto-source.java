package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

final class GraphCellLinkedGuestTest {
    @TempDir Path temp;
    @Test void actualLinkedGraphGuest() throws Exception {
        var fixture = Files.readString(Path.of("fixtures/graph-cell/graph-cell.atto"));
        var driver = Files.readString(Path.of("fixtures/graph-cell/driver.atto"));
        Path entry = Files.writeString(temp.resolve("graph.atto"), fixture + driver);
        assertNotNull(LinkedProgramRunner.validate(entry));
        var out = new GraphCellStreamVerifier();
        var err = new OutputStream() {
            @Override public void write(int b) {
                throw new AssertionError("unexpected guest stderr");
            }
        };
        var result = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err);
        assertEquals(0, result.exitStatus());
        assertEquals(2097168, out.finish());
        System.out.println("JAVA_ATTO_GRAPH_GUEST_PASS inputs=65536 cells=2097152 rejected=16 profile=serverJit");
    }
}
