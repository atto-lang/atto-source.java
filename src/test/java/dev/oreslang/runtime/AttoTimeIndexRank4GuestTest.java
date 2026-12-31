package dev.oreslang.runtime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
final class AttoTimeIndexRank4GuestTest {
  @TempDir Path temp;
  @Test void executeCanonicalGuest() throws Exception {
    Path entry=temp.resolve("main.atto");
    String dir="tests/fixtures/time-index-rank4-v1/";
    Files.writeString(entry, Files.readString(Path.of(dir+"kernels.atto"))+Files.readString(Path.of(dir+"main-suffix.atto")));
    var out=new ByteArrayOutputStream();
    var err=new ByteArrayOutputStream();
    var result=LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),out,err);
    assertEquals(100,result.exitStatus(),()->err.toString(StandardCharsets.UTF_8));
    assertEquals("",out.toString(StandardCharsets.UTF_8));
  }

  @Test void checkedScalarArrowAndNegativeControls() throws Exception {
    String positive = """
        pub fnc main() -> int {
          let mut int x = 40;
          const int y = 1;
          let mut bool flag = false;
          set x <- x + y;
          set x <- x + 1;
          val Array<int> numbers = Array.of(1, 2, 3);
          set x <- numbers.size + 39;
          set flag <- x eq 42;
          let String text = "a";
          val String suffix = "b";
          set text <- text + suffix;
          if flag && text eq "ab" then return x; fi
          return 7;
        }
        """;
    Path entry=temp.resolve("arrow.atto");
    Files.writeString(entry,positive);
    var out=new ByteArrayOutputStream();
    var err=new ByteArrayOutputStream();
    var result=LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),out,err);
    assertEquals(42,result.exitStatus(),()->err.toString(StandardCharsets.UTF_8));
    for (String body : new String[]{
        "const int x = 1; set x <- x + 1; return x;",
        "let mut int x = 1; set x <- true; return x;",
        "let mut string x = \"a\"; const string y = \"b\"; set x <- y; return 42;",
        "let mut int x = 1; set x <- missing; return x;"
    }) {
      assertThrows(IllegalArgumentException.class,
          () -> dev.oreslang.compiler.OresCompiler.parseAndTypeCheck("pub fnc main() -> int {"+body+"}"),body);
    }
  }
}
