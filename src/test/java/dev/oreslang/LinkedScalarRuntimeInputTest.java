package dev.oreslang;

import dev.oreslang.compiler.LinkedScalarGuestC;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class LinkedScalarRuntimeInputTest {
    @TempDir Path temp;
    private static final String ENTRY="src/main.atto";
    private static final Map<String,String> SOURCE=Map.of(
            "src/leaf.atto","pub fnc product(int a,int b): int { return a*b; }",
            "src/middle.atto","import fnc {product} from \"./leaf.atto\"; "
                    +"pub fnc combine(int a,int b,int c): int { return product(a,b)+c; }",
            ENTRY,"import fnc {combine} from \"./middle.atto\"; "
                    +"pub fnc evaluate(int a,int b,int c): int { return combine(a,b,c); }");
    private record Outcome(int status,String output) {}
    private record Vector(long a,long b,long c) {
        String input() { return a+" "+b+" "+c+"\n"; }
        long expected() {
            long product=BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).longValueExact();
            return BigInteger.valueOf(product).add(BigInteger.valueOf(c)).longValueExact();
        }
    }
    private static final String DRIVER="""
            #include <stdint.h>
            #include <inttypes.h>
            #include <stdio.h>
            extern int64_t atto_guest(int64_t, int64_t, int64_t);
            int main(void) {
                int64_t a,b,c;
                int n;
                while ((n=scanf("%" SCNd64 " %" SCNd64 " %" SCNd64, &a,&b,&c))==3)
                    printf("%" PRId64 "\\n", atto_guest(a,b,c));
                return n==EOF ? 0 : 65;
            }
            """;
    private Outcome run(Path dir,List<String> command,String input) throws Exception {
        Path in=dir.resolve("input.txt"),out=dir.resolve("output.txt");
        Files.writeString(in,input);
        Process p=new ProcessBuilder(command).directory(dir.toFile())
                .redirectInput(in.toFile()).redirectErrorStream(true)
                .redirectOutput(out.toFile()).start();
        if(!p.waitFor(40,TimeUnit.SECONDS)) {
            p.destroyForcibly(); throw new AssertionError("process timeout");
        }
        return new Outcome(p.exitValue(),Files.readString(out));
    }
    @Test void actualNativeLinkedRuntimeInputDifferential() throws Exception {
        String c=LinkedScalarGuestC.emitFunction(SOURCE,ENTRY,"evaluate",3);
        assertFalse(c.contains("int main("));
        assertEquals(c,LinkedScalarGuestC.emitFunction(SOURCE,ENTRY,"evaluate",3));
        var accepted=new ArrayList<Vector>();
        var rejected=new ArrayList<Vector>();
        long[] boundaries={Long.MIN_VALUE,Long.MIN_VALUE+1,-3037000500L,
                -3037000499L,-1,0,1,2,3037000499L,3037000500L,
                Long.MAX_VALUE-1,Long.MAX_VALUE};
        for(long a:boundaries)for(long b:boundaries)for(long d:boundaries) {
            Vector v=new Vector(a,b,d);
            try { v.expected(); accepted.add(v); }
            catch(ArithmeticException e) { rejected.add(v); }
        }
        // Additional guaranteed in-range independent runtime values.
        var rng=new SplittableRandom(0x4174746fL);
        for(int i=0;i<4096;i++) {
            Vector v=new Vector(rng.nextLong(-1000000,1000001),
                    rng.nextLong(-1000000,1000001),rng.nextLong(-1000000,1000001));
            v.expected();accepted.add(v);
        }
        StringBuilder input=new StringBuilder(),expected=new StringBuilder();
        for(Vector v:accepted) {
            input.append(v.input()); expected.append(v.expected()).append('\n');
        }
        assertEquals(5824,accepted.size()+rejected.size());
        for(String cc:List.of("gcc","clang")) {
            Path dir=Files.createTempDirectory(temp,cc);
            Files.writeString(dir.resolve("guest.c"),c);
            Files.writeString(dir.resolve("driver.c"),DRIVER);
            var flags=List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic",
                    "-fsanitize=undefined","-fno-sanitize-recover=all");
            var build=new ArrayList<>(flags);
            build.addAll(List.of("-c","guest.c","-o","guest.o"));
            Outcome o=run(dir,build,"");
            assertEquals(0,o.status,o::output);
            var link=new ArrayList<>(flags);
            link.addAll(List.of("driver.c","guest.o","-o","guest"));
            o=run(dir,link,"");
            assertEquals(0,o.status,o::output);
            Files.delete(dir.resolve("guest.c"));
            Files.delete(dir.resolve("driver.c"));
            Files.delete(dir.resolve("guest.o"));
            o=run(dir,List.of("./guest"),input.toString());
            assertEquals(0,o.status,o::output);
            assertEquals(expected.toString(),o.output);
            // Every overflow case is a separate executable invocation because
            // v1 overflow is process-terminal. Distinguish the trap from UB.
            for(Vector v:rejected) {
                Outcome bad=run(dir,List.of("./guest"),v.input());
                assertEquals(70,bad.status,()->v+" "+bad.output);
                assertEquals("ORES_I64_OVERFLOW\n",bad.output,()->v.toString());
            }
            System.out.printf("LINKED_SCALAR_RUNTIME_INPUT_PASS toolchain=%s accepted=%d rejected=%d total=%d%n",
                    cc,accepted.size(),rejected.size(),accepted.size()+rejected.size());
        }
    }
    @Test void exactPublicEntryAbiAndOldMainContract() {
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emitFunction(SOURCE,ENTRY,"evaluate",2));
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emitFunction(SOURCE,ENTRY,"missing",3));
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emitFunction(SOURCE,ENTRY,"evaluate",9));
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emit(SOURCE,ENTRY));
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emitFunction(
                Map.of(ENTRY,"fnc hidden(int x): int { return x; }"),ENTRY,"hidden",1));
    }
}
