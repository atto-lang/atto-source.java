package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32PrimitiveCompilerTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000,8);

    private void reject(String name,String source) {
        Path output=root.resolve(name);
        var failure=assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output));
        assertTrue(failure.getMessage().startsWith("RT-CHECKED-I32:"),failure.toString());
        assertFalse(Files.exists(output),"rejected source must not publish artifacts");
    }

    @Test
    void unknownArithmeticAndIntermediateOverflowRejectBeforeEmission() {
        reject("add","pub fnc main(i32 x): i32 { const i32 k = 1; return x + k; }");
        reject("sub","pub fnc main(i32 x): i32 { const i32 k = 1; return x - k; }");
        reject("mul","pub fnc main(i32 x): i32 { return x * x; }");
        reject("neg","pub fnc main(i32 x): i32 { return -x; }");
        reject("intermediate","pub fnc main(i32 x): i32 { const i32 k = 1; return (x + k) - k; }");
    }

    @Test
    void divisionGivesADoubleAndNeverATruncatedI32() {
        Path output=root.resolve("division");
        var failure=assertThrows(IllegalArgumentException.class,()->CheckedI32PrimitiveCompiler.compile(
                "pub fnc main(i32 x): i32 { const i32 k = 2; return x / k; }","main",1,BUDGET,output));
        assertTrue(failure.getMessage().contains("FLOAT"),failure.toString());
        assertFalse(Files.exists(output),"rejected source must not publish artifacts");
        reject("division-compared","pub fnc main(i32 x): i32 { do if x / x > 0.5 then return 1; else return 0; fi }");
    }

    @Test
    void unknownCalleeResultAndUnreachableOverflowReject() {
        reject("callee","""
            pub fnc identity(i32 x): i32 { return x; }
            pub fnc main(i32 x): i32 { const i32 k = 1; return identity(x) + k; }
            """);
        reject("unreachable","""
            pub fnc bad(i32 x): i32 { return -x; }
            pub fnc main(i32 x): i32 { return x; }
            """);
    }

    @Test
    void provenArithmeticEmitsAndExecutesFullDomainBoundarySamples() throws Exception {
        Path output=root.resolve("accepted");
        var artifact=CheckedI32PrimitiveCompiler.compile("""
            pub fnc identity(i32 x): i32 {
                const i32 zero = 0;
                const i32 one = 1;
                return ((x + zero) - zero) * one;
            }
            pub fnc main(i32 x): i32 {
                const i32 zero = 0;
                const i32 two = 2;
                const i32 three = 3;
                const i32 six = two * three;
                const i32 neg = -six;
                do if x eq zero then return neg; fi
                return identity(x);
            }
            ""","main",1,BUDGET,output);
        assertEquals(2,artifact.classfileReport().verifiedMethods());
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader)
                    .getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1,0,1,Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(x==0?-6:x,method.invoke(null,x));
        }
    }
}
