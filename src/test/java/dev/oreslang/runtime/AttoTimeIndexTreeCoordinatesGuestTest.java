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
    String dir="tests/fixtures/time-index-tree-coordinates-v1/";
    String source=Files.readString(Path.of(dir+"kernels.atto"))+Files.readString(Path.of(dir+"main-suffix.atto"));
    checkGuest(source, 100);
    checkGuest(source.replace("return Some(node + node + 1);", "return Some(node + node + 0);"), 45);
    checkGuest(source.replace("if node <= 0 || node >= leaf_base", "if node < 0 || node >= leaf_base"), 50);
  }

  private void checkGuest(String source, int expected) throws Exception {
    Path entry=Files.createDirectory(temp.resolve("case-"+expected)).resolve("main.atto");
    Files.writeString(entry, source);
    var out=new ByteArrayOutputStream();
    var err=new ByteArrayOutputStream();
    var result=LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),out,err);
    assertEquals(expected,result.exitStatus(),()->err.toString(StandardCharsets.UTF_8));
    assertEquals("",out.toString(StandardCharsets.UTF_8));
  }

}
