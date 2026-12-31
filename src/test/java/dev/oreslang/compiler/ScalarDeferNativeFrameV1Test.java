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
final class ScalarDeferNativeFrameV1Test {
    @TempDir Path temp;
    private static String source(int n) {
        var s = new StringBuilder("pub fnc main(): int {\n");
        for (int i=1;i<=n;i++) s.append("defer (|int value| -> || -> { stdio.println(value); })(")
                .append(i).append(");\n");
        return s.append("return 42; }").toString();
    }
    private String run(Path dir, List<String> args) throws Exception {
        Path log = dir.resolve("command.log");
        var p = new ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!p.waitFor(45, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            fail("native command timeout: " + args);
        }
        String out = Files.readString(log);
        assertEquals(0, p.exitValue(), () -> args + "\n" + out);
        return out;
    }

    @Test
    void generatedNativeCodeExecutesAllOrdinaryCleanupFailureMasks() throws Exception {
        StringBuilder guest = new StringBuilder();
        StringBuilder driver = new StringBuilder("""
                #include <stdint.h>
                #include <stdio.h>
                #include <stdlib.h>
                static unsigned mask;
                static int seen[8], count;
                static int callback(int64_t v) {
                  if (count >= 8 || v < 1 || v > 8) abort();
                  seen[count++] = (int)v;
                  return (mask & (1u << (unsigned)(v-1))) ? (int)v+100 : 0;
                }
                typedef int (*guest_fn)(int64_t *, int (*)(int64_t));
                """);
        for(int n=1;n<=8;n++) {
            String c=ScalarDeferNativeFrameV1.emit(source(n), n*8);
            assertEquals(c,ScalarDeferNativeFrameV1.emit(source(n), n*8));
            assertTrue(c.contains("_Alignas(8) volatile int64_t captures["+n+"]"));
            assertFalse(c.contains("malloc("));
            guest.append("#define atto_defer_guest atto_defer_guest_").append(n).append('\n')
                    .append(c).append("#undef atto_defer_guest\n");
            driver.append("extern int atto_defer_guest_").append(n)
                    .append("(int64_t *, int (*)(int64_t));\n");
        }
        driver.append("int main(void) { guest_fn cases[] = {");
        for(int n=1;n<=8;n++)driver.append(n==1?"":",").append("atto_defer_guest_").append(n);
        driver.append("""
                };
                  int outcomes=0;
                  for(int n=1;n<=8;n++) {
                    guest_fn guest=cases[n-1];
                    int64_t out=99;
                    count=0;
                    if(guest(NULL,callback)!=-1 || guest(&out,NULL)!=-1 || count || out!=99) return 10;
                    for(mask=0;mask<(1u<<n);mask++) {
                      count=0; out=99;
                      int status=guest(&out,callback), expected=0;
                      if(count!=n) return 11;
                      for(int i=0;i<n;i++) {
                        int v=n-i;
                        if(seen[i]!=v) return 12;
                        if(!expected && (mask & (1u<<(v-1)))) expected=v+100;
                      }
                      if(status!=expected || out!=(expected ? 99 : 42)) return 13;
                      outcomes++;
                    }
                  }
                  printf("NATIVE_DEFER_MASK_PASS outcomes=%d\\n",outcomes);
                  return 0;
                }
                """);
        int executions=0;
        for(String cc:List.of("gcc","clang")) {
            for(String opt:List.of("-O0","-O2")) {
                Path dir=Files.createTempDirectory(temp,cc);
                Files.writeString(dir.resolve("guest.c"),guest);
                Files.writeString(dir.resolve("driver.c"),driver);
                run(dir,List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic",
                        "-fstack-protector-strong","-fstack-usage","-c","guest.c","-o","guest.o"));
                // Preserve compiler stack canaries; their fatal failure handler
                // is the only permitted undefined import. Reject every other
                // dependency, including allocators and arbitrary helper calls.
                String symbols=run(dir,List.of("nm","-u","guest.o"));
                System.out.println("NATIVE_DEFER_IMPORTS "+cc+" "+opt+" "+symbols.strip());
                for(String symbol:symbols.lines().filter(l->!l.isBlank()).toList())
                    // Mach-O adds an underscore; arm64 reads the canary through a global.
                    assertTrue(symbol.strip().matches("(U )?_{2,3}stack_chk_(fail|guard)"),symbols);

                var usage=Files.readString(dir.resolve("guest.su"));
                assertEquals(8,usage.lines().filter(l->l.contains("atto_defer_guest_")).count());
                for(String line:usage.lines().filter(l->l.contains("atto_defer_guest_")).toList()) {
                    String[] fields=line.split("\\s+");
                    assertEquals("static",fields[fields.length-1],line);
                    int bytes=Integer.parseInt(fields[fields.length-2]);
                    assertTrue(bytes>0 && bytes<=512,line);
                }
                var sanitized=new java.util.ArrayList<>(List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic",
                        "-fsanitize=address,undefined","-fno-sanitize-recover=all",
                        "guest.c","driver.c","-o","guest"));
                // Darwin executables are always position independent.
                if(!System.getProperty("os.name").startsWith("Mac"))sanitized.addAll(List.of("-fno-pie","-no-pie"));
                run(dir,sanitized);
                assertEquals("NATIVE_DEFER_MASK_PASS outcomes=510\n",run(dir,List.of("./guest")));
                executions+=510;
            }
        }
        assertEquals(2040,executions);
        System.out.println("NATIVE_DEFER_FRAME_PASS executions=2040 compilers=2 optimization_levels=2");
    }

    @Test
    void unsupportedSourceAndInsufficientBudgetAreRejectedBeforeEmission() {
        assertThrows(IllegalArgumentException.class,()->ScalarDeferNativeFrameV1.emit(source(2),15));
        assertThrows(IllegalArgumentException.class,()->ScalarDeferNativeFrameV1.emit(source(9),72));
        assertThrows(IllegalArgumentException.class,()->ScalarDeferNativeFrameV1.emit(
                source(1).replace("stdio.println(value)","stdio.println(99)"),8));
    }
}
