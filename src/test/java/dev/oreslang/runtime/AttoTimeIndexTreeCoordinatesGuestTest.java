package dev.oreslang.runtime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
final class AttoTimeIndexTreeCoordinatesGuestTest {
  @TempDir Path temp;
  @Test void executeCanonicalGuest() throws Exception {
    Path entry=temp.resolve("main.atto");
    String dir="tests/fixtures/time-index-tree-coordinates-v1/";
    Files.writeString(entry, Files.readString(Path.of(dir+"kernels.atto"))+Files.readString(Path.of(dir+"main-suffix.atto")));
    var out=new ByteArrayOutputStream();
    var err=new ByteArrayOutputStream();
    var result=LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),out,err);
    assertEquals(100,result.exitStatus(),()->err.toString(StandardCharsets.UTF_8));
    assertEquals("",out.toString(StandardCharsets.UTF_8));
  }

}
