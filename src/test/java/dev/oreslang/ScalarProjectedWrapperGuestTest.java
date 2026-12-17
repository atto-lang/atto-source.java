package dev.oreslang;

import dev.oreslang.compiler.LinkedScalarGuestC;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ScalarProjectedWrapperGuestTest {
    @TempDir Path temp;
    private String run(Path dir,List<String> command,int expected)throws Exception {
        var log=Files.createTempFile(dir,"log",".txt");
        var p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)){p.destroyForcibly();fail("process timeout");}
        String out=Files.readString(log);assertEquals(expected,p.exitValue(),out);return out;
    }
    @Test void actualGuestProjectionAndEagerTrap()throws Exception {
        String entry="src/main.atto";
        String prefix="fnc target(int a,int b): int { return a-b; } ";
        String[] forwards={"a,b","b,a","a,a","a,a","a,b"};
        String[] arguments={"44,2","2,44","44,2","44,target(9223372036854775807,-1)","9223372036854775807,-1"};
        String[] expected={"42\n","42\n","0\n","ORES_I64_OVERFLOW\n","ORES_I64_OVERFLOW\n"};
        int outcomes=0;
        for(int i=0;i<forwards.length;i++) {
            String source=prefix+"fnc wrap(int a,int b): int { return target("+forwards[i]+"); } "
                    +"pub fnc evaluate(): int { return wrap("+arguments[i]+"); }";
            var sources=Map.of(entry,source);
            String before=LinkedScalarGuestC.emitFunction(sources,entry,"evaluate",0);
            String after=LinkedScalarGuestC.emitProjectedWrapperFunction(sources,entry,"evaluate",0);
            assertTrue(before.contains(" = atto_f1("),before);
            assertFalse(after.contains(" = atto_f1("),after);
            for(String c:List.of(before,after)) for(String cc:List.of("gcc","clang")) {
                Path dir=Files.createTempDirectory(temp,cc);
                Files.writeString(dir.resolve("guest.c"),c+"\nint main(void){printf(\"%\" PRId64 \"\\n\",atto_guest());return 0;}\n");
                run(dir,List.of(cc,"-std=c11","-O0","-Wall","-Wextra","-Werror","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"),0);
                assertEquals(expected[i],run(dir,List.of("./guest"),i>=3?70:0));outcomes++;
            }
        }
        assertEquals(20,outcomes);
        System.out.println("JAVA_WRAPPER_NATIVE_PASS outcomes=20");
    }
}
