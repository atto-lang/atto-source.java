package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32ContextSummaryTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000,8);
    private static final String IDENTITY = """
        pub fnc identity(i32 x): i32 { return x; }
        """;

    private void check(String name,String source,IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        var artifact=CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
        assertTrue(artifact.classfileReport().verifiedMethods()>=2);
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-32768,-1,0,1,32767,
                    Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(oracle.applyAsInt(x),method.invoke(null,x),"input="+x);
        }
    }

    private void reject(String name,String source) {
        Path output=root.resolve(name);
        assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }

    @Test
    void guardedArgumentRangePropagatesThroughNestedCalls() throws Exception {
        check("guarded",IDENTITY+"""
            pub fnc relay(i32 x): i32 { return identity(x); }
            pub fnc main(i32 x): i32 {
                const i32 max = 2147483647; const i32 one = 1;
                do if x eq max then return x; fi
                return relay(x) + one;
            }
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
    }

    @Test
    void distinctArgumentVectorsKeepSeparateSummaries() throws Exception {
        check("distinct",IDENTITY+"""
            pub fnc main(i32 x): i32 {
                const i32 a = identity(2);
                const i32 b = identity(7);
                return a * b;
            }
            """,x->14);
        check("ordered","""
            pub fnc first(i32 a,i32 b): i32 { return a; }
            pub fnc main(i32 x): i32 {
                const i32 max = 2147483647; const i32 one = 1;
                const i32 a = first(one,max);
                const i32 b = first(max,one);
                return b - a;
            }
            """,x->Integer.MAX_VALUE-1);
    }

    @Test
    void narrowCallsCannotAuthorizeUnsafeFullDomainOrReuseAnotherContext() {
        reject("unsafe-full","""
            pub fnc inc(i32 x): i32 { const i32 one = 1; return x + one; }
            pub fnc main(i32 x): i32 { return inc(0); }
            """);
        reject("cache-cross",IDENTITY+"""
            pub fnc main(i32 x): i32 {
                const i32 a = identity(0);
                const i32 max = 2147483647; const i32 one = 1;
                const i32 b = identity(max);
                return b + one;
            }
            """);
        reject("wide",IDENTITY+"""
            pub fnc main(i32 x): i32 {
                const i32 a = identity(0);
                const i32 one = 1;
                return identity(x) + one;
            }
            """);
        reject("recursive","""
            pub fnc recur(i32 x): i32 { return recur(0); }
            pub fnc main(i32 x): i32 { return recur(x); }
            """);
    }
}
