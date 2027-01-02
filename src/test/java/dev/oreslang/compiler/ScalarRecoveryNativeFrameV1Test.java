package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(180)
final class ScalarRecoveryNativeFrameV1Test {
    @TempDir Path temp;
    private static String source(int n,boolean raised) {
        var s=new StringBuilder("pub fnc main(): int {\n");
        for(int i=1;i<=n;i++)
            s.append("recover (|int value| -> |err, cursor| -> { return value; })(")
                    .append(i).append(");\n");
        return s.append(raised?"raise! new Error(\"original\"); }":"return 42; }").toString();
    }
    private String run(Path dir,List<String> args)throws Exception {
        var log=dir.resolve("command.log");
        var p=new ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(45,TimeUnit.SECONDS)){p.destroyForcibly();fail("timeout "+args);}
        var output=Files.readString(log);
        assertEquals(0,p.exitValue(),()->args+"\n"+output);
        return output;
    }
    @Test void actualCheckedSourceNativeNormalAndRaisedPaths()throws Exception {
        var guest=new StringBuilder();
        var driver=new StringBuilder("""
                #include <stdint.h>
                #include <stdio.h>
                typedef int (*guest_fn)(int64_t *);
                """);
        for(int n=1;n<=8;n++)for(boolean raised:List.of(false,true)) {
            String name="atto_recover_guest_"+n+"_"+(raised?1:0);
            String c=ScalarRecoveryNativeFrameV1.emit(source(n,raised),n*8);
            assertEquals(c,ScalarRecoveryNativeFrameV1.emit(source(n,raised),n*8));
            assertTrue(c.contains("_Alignas(8) volatile int64_t captures["+n+"]"));
            if(raised)assertTrue(c.contains("result = captures["+(n-1)+"]"));
            else assertTrue(c.contains("result = INT64_C(42)"));
            guest.append("#define atto_recover_guest ").append(name).append('\n')
                    .append(c).append("#undef atto_recover_guest\n");
            driver.append("extern int ").append(name).append("(int64_t *);\n");
        }
        driver.append("int main(void) { guest_fn f[] = {");
        for(int n=1;n<=8;n++)for(int raised=0;raised<2;raised++)
            driver.append(n==1&&raised==0?"":",").append("atto_recover_guest_"+n+"_"+raised);
        driver.append("""
                };
                  for(int n=1;n<=8;n++) for(int raised=0;raised<2;raised++) {
                    guest_fn guest=f[(n-1)*2+raised];
                    int64_t out=99;
                    if(guest(NULL)!=-1) return 10;
                    if(guest(&out)!=0 || out!=(raised?n:42)) return 11;
                  }
                  puts("NATIVE_RECOVER_SOURCE_PASS outcomes=16");
                  return 0;
                }
                """);
        int cases=0;
        for(String cc:List.of("gcc","clang"))for(String opt:List.of("-O0","-O2")) {
            var dir=Files.createTempDirectory(temp,cc);
            Files.writeString(dir.resolve("guest.c"),guest);
            Files.writeString(dir.resolve("driver.c"),driver);
            run(dir,List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic",
                    "-fstack-protector-strong","-fstack-usage","-c","guest.c","-o","guest.o"));
            String symbols=run(dir,List.of("nm","-u","guest.o"));
            for(String l:symbols.lines().filter(x->!x.isBlank()).toList())
                // Mach-O adds an underscore; arm64 reads the canary through a global.
                assertTrue(l.strip().matches("(U )?_{2,3}stack_chk_(fail|guard)"),symbols);
            var lines=Files.readString(dir.resolve("guest.su")).lines()
                    .filter(l->l.contains("atto_recover_guest_")).toList();
            assertEquals(16,lines.size());
            for(String l:lines){
                String[] f=l.split("\\s+");
                assertEquals("static",f[f.length-1],l);
                // A leaf can use zero additional stack bytes (red zone).
                int bytes=Integer.parseInt(f[f.length-2]);
                assertTrue(bytes>=0&&bytes<=512,l);
            }
            var sanitized=new java.util.ArrayList<>(List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic",
                    "-fsanitize=address,undefined","-fno-sanitize-recover=all",
                    "guest.c","driver.c","-o","guest"));
                // Darwin executables are always position independent.
                if(!System.getProperty("os.name").startsWith("Mac"))sanitized.addAll(List.of("-fno-pie","-no-pie"));
                run(dir,sanitized);
            assertEquals("NATIVE_RECOVER_SOURCE_PASS outcomes=16\n",run(dir,List.of("./guest")));
            cases+=16;
        }
        assertEquals(64,cases);
        System.out.println("NATIVE_RECOVER_FRAME_PASS executions=64 compilers=2 optimization_levels=2");
    }
    @Test void rejectsUnsupportedOrOverBudgetBeforeCodegen(){
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryNativeFrameV1.emit(source(2,true),15));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryNativeFrameV1.emit(source(9,true),72));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryNativeFrameV1.emit(source(1,true).replace("raise!","panic!"),8));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryNativeFrameV1.emit(source(1,true).replace("raise!","throw!"),8));
    }
}
